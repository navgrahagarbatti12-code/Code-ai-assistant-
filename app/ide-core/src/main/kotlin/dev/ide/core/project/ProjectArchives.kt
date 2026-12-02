package dev.ide.core.project

import dev.ide.platform.ProjectFiles
import java.io.IOException
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipException
import java.util.zip.ZipFile

/**
 * A project handed over as a `.zip` (a GitHub "Download ZIP", a wizard's output, a folder zipped on another
 * device): unpacked into a staging folder, then searched for the project inside, because the project is rarely
 * the archive's root. A download wraps it in `repo-main/`, and a samples repository holds a dozen projects side by
 * side. The import itself is the folder import's; this only gets the folder to it.
 *
 * Two more shapes of download are handled so they import instead of reporting "no project":
 *  - A **zip inside a zip** (a downloaded repository zipped again, or a mail/chat app that wraps attachments):
 *    when the archive holds no project but holds archives, those are unpacked next to themselves, up to
 *    [MAX_NESTED_LAYERS] deep, under the same size and entry budget as the outer one.
 *  - A zip whose entry names are not UTF-8 (written by Windows Explorer or an older tool with a legacy code
 *    page): opening it as UTF-8 fails, so it is opened again with the legacy zip code page. Without that the
 *    archive was reported as "not a zip".
 */
object ProjectArchives {

    /** What an archive held: where it was unpacked, and the project roots found in it, shallowest first. */
    class Contents(val root: Path, val projects: List<Found>)

    /** One project root inside an archive, with [relativePath] for telling several apart ("" for the root). */
    class Found(val path: Path, val relativePath: String, val kind: ImportableKind)

    /** Thrown when an archive's entries would unpack past [MAX_BYTES] or [MAX_ENTRIES]: a zip bomb, or not a project. */
    class TooLarge(message: String) : IOException(message)

    /** Far beyond any project's sources; the cap is there for archives that only claim to be one. */
    const val MAX_BYTES: Long = 2L * 1024 * 1024 * 1024
    const val MAX_ENTRIES: Int = 200_000

    /** How deep to look for a project root: `repo-main/samples/App` is three levels down. */
    private const val SEARCH_DEPTH = 4

    /** How many archives-inside-archives to open one after another when no project is found (zip in zip in zip). */
    const val MAX_NESTED_LAYERS: Int = 3

    /** Most inner archives opened in one layer; a folder of dozens of zips is a download folder, not a wrapper. */
    private const val MAX_NESTED_PER_LAYER = 8

    /** How far below the unpacked root an inner archive is looked for (`root/wrapper/inner.zip`). */
    private const val NESTED_SEARCH_DEPTH = 3

    /** Bytes and entries unpacked so far, shared by an archive and everything inside it. */
    private class Budget {
        var bytes = 0L
        var entries = 0
    }

    /**
     * Unpack [archive] into [dest] (created; expected empty) and return the project roots [inspect] recognizes in
     * it. Null when [archive] is not a zip at all.
     *
     * Skipped while unpacking: macOS's `__MACOSX` resource forks, their `._name` copies that some tools leave
     * beside the real file (a `._MainActivity.kt` is binary and would be compiled as a source), `.DS_Store`,
     * `Thumbs.db` and `desktop.ini`, build outputs and the Gradle cache (`build/`, `.gradle/`; the import would
     * drop them anyway, and they are most of a zipped project's bytes), and installable packages, raw dex and
     * compiled classes (`.apk`, `.aab`, `.dex`, ...). The build outputs and packages only outside a source tree
     * ([ProjectFiles]): a package named `build` or an `.apk` under `src/main/assets` is the project's own.
     * Libraries (`.jar`, `.aar`, `.so`) always come through. An entry whose name would land outside [dest]
     * fails the whole archive.
     *
     * When nothing in it is a project but it holds archives, those are unpacked too (see the class notes).
     */
    fun extract(archive: Path, dest: Path, inspect: (Path) -> ImportableKind): Contents? {
        val zip = openZip(archive) ?: return null
        val root = dest.toAbsolutePath().normalize()
        val budget = Budget()
        zip.use { unpack(it, root, budget) }
        var projects = find(root, inspect)
        var layer = 0
        while (projects.isEmpty() && layer < MAX_NESTED_LAYERS && unpackNested(root, budget)) {
            projects = find(root, inspect)
            layer++
        }
        return Contents(root, projects)
    }

    /**
     * Open [archive] as a zip. Entry names are UTF-8 by default; an archive written with a legacy code page
     * fails that (a [ZipException] on current JDKs, an [IllegalArgumentException] on older ones and on
     * Android), so it is opened again with the zip format's original code page. Null when it is no zip either way.
     */
    private fun openZip(archive: Path): ZipFile? {
        try {
            return ZipFile(archive.toFile())
        } catch (_: ZipException) {
        } catch (_: IllegalArgumentException) {
        }
        val legacy = if (Charset.isSupported("IBM437")) Charset.forName("IBM437") else Charsets.ISO_8859_1
        return try {
            ZipFile(archive.toFile(), legacy)
        } catch (_: ZipException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun unpack(zip: ZipFile, root: Path, budget: Budget) {
        Files.createDirectories(root)
        for (entry in zip.entries()) {
            if (++budget.entries > MAX_ENTRIES) throw TooLarge("The archive has more than $MAX_ENTRIES entries")
            val name = entry.name.replace('\\', '/')
            if (skipped(name)) continue
            val target = root.resolve(name).normalize()
            if (!target.startsWith(root) || target == root) {
                if (target == root) continue
                throw IOException("The archive entry '$name' points outside the project")
            }
            if (entry.isDirectory) {
                Files.createDirectories(target)
                continue
            }
            Files.createDirectories(target.parent)
            zip.getInputStream(entry).use { input ->
                Files.newOutputStream(target).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        budget.bytes += n
                        if (budget.bytes > MAX_BYTES) throw TooLarge("The archive unpacks to more than ${MAX_BYTES shr 30} GB")
                        out.write(buffer, 0, n)
                    }
                }
            }
        }
    }

    /**
     * Unpack the archives lying in the top few levels of [root] each into a folder named after it, beside it,
     * and remove the archive file. True when at least one was unpacked. Archives under a `src` folder are
     * project resources, not wrappers, and a file named `.zip` that is not one is left alone.
     */
    private fun unpackNested(root: Path, budget: Budget): Boolean {
        val inner = try {
            Files.walk(root, NESTED_SEARCH_DEPTH).use { paths ->
                paths.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".zip", ignoreCase = true) }
                    .filter { !ProjectFiles.inSourceTree(root.relativize(it).toString()) }
                    .sorted()
                    .limit(MAX_NESTED_PER_LAYER.toLong())
                    .toList()
            }
        } catch (_: IOException) {
            return false
        }
        var any = false
        for (file in inner) {
            val zip = openZip(file) ?: continue
            zip.use { unpack(it, freeFolderBeside(file), budget) }
            Files.deleteIfExists(file)
            any = true
        }
        return any
    }

    /** A folder name beside [archive] taken from its own name, `-2`, `-3`... when that is already in use. */
    private fun freeFolderBeside(archive: Path): Path {
        val stem = archive.fileName.toString().substringBeforeLast('.').ifBlank { "archive" }
        val parent = archive.parent
        var candidate = parent.resolve(stem)
        var n = 2
        while (Files.exists(candidate)) candidate = parent.resolve("$stem-${n++}")
        return candidate
    }

    /**
     * The project roots under [root], shallowest first, not looking inside one once found (its modules are part
     * of it). A root that is itself a project is the only answer.
     */
    fun find(root: Path, inspect: (Path) -> ImportableKind): List<Found> {
        val found = ArrayList<Found>()
        var level = listOf(root)
        for (depth in 0..SEARCH_DEPTH) {
            val next = ArrayList<Path>()
            for (dir in level) {
                val kind = runCatching { inspect(dir) }.getOrDefault(ImportableKind.NONE)
                if (kind != ImportableKind.NONE) {
                    found += Found(dir, root.relativize(dir).toString().replace('\\', '/'), kind)
                    continue
                }
                runCatching {
                    Files.newDirectoryStream(dir).use { children ->
                        children.filter { Files.isDirectory(it) && !it.fileName.toString().startsWith(".") }
                            .sortedBy { it.fileName.toString().lowercase() }
                            .forEach(next::add)
                    }
                }
            }
            if (next.isEmpty()) break
            level = next
        }
        return found
    }

    /** Only `build/`: other output-looking names (`bin/`, `out/`) are too likely to be the user's own here. */
    private val IMPORT_OUTPUT_DIRS = setOf("build")

    private fun skipped(name: String): Boolean {
        val segments = name.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return true
        if (segments.first() == "__MACOSX" || segments.last() == ".DS_Store") return true
        // Windows' folder metadata, and macOS's `._name` resource-fork copies (only ever files, never sources).
        if (!name.endsWith("/")) {
            val file = segments.last()
            if (file.startsWith("._") || file.equals("Thumbs.db", ignoreCase = true) || file.equals("desktop.ini", ignoreCase = true)) return true
        }
        // A directory segment named so; the last segment of a file entry is the file itself.
        val dirs = if (name.endsWith("/")) segments else segments.dropLast(1)
        if (dirs.any { it == ".gradle" }) return true
        return ProjectFiles.isBuildOutput(name, isDirectory = name.endsWith("/"), outputDirs = IMPORT_OUTPUT_DIRS)
    }
}
