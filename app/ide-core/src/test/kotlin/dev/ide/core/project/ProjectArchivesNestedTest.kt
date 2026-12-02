package dev.ide.core.project

import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The downloads [ProjectArchivesTest] does not cover: a zip that only holds another zip (a repository downloaded
 * and zipped again), a zip written with a legacy code page for its file names, and the junk files some tools put
 * beside the real ones.
 */
class ProjectArchivesNestedTest {

    private val dir = createTempDirectory("project-archives-nested")

    @AfterTest
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    private val inspect: (Path) -> ImportableKind = { d ->
        if (Files.exists(d.resolve("settings.gradle.kts")) || Files.exists(d.resolve("settings.gradle"))) ImportableKind.EXTERNAL
        else ImportableKind.NONE
    }

    /** The bytes of a zip holding [entries] (name to content). */
    private fun zipBytes(entries: List<Pair<String, ByteArray>>, charset: Charset = Charsets.UTF_8): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes, charset).use { out ->
            for ((name, data) in entries) {
                out.putNextEntry(ZipEntry(name))
                out.write(data)
                out.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    private fun text(vararg entries: Pair<String, String>) = entries.map { (n, t) -> n to t.toByteArray() }

    private fun zipFile(entries: List<Pair<String, ByteArray>>, charset: Charset = Charsets.UTF_8): Path {
        val file = dir.resolve("in-${System.nanoTime()}.zip")
        Files.write(file, zipBytes(entries, charset))
        return file
    }

    private fun extract(archive: Path) = ProjectArchives.extract(archive, dir.resolve("out-${System.nanoTime()}"), inspect)

    private val project = text(
        "MyApp-main/settings.gradle.kts" to "rootProject.name = \"MyApp\"",
        "MyApp-main/app/build.gradle.kts" to "plugins {}",
        "MyApp-main/app/src/main/java/A.java" to "class A {}",
    )

    @Test
    fun aZipInsideAZipIsUnpackedAndItsProjectFound() {
        val outer = zipFile(listOf("MyApp-main.zip" to zipBytes(project)))
        val contents = assertNotNull(extract(outer))
        assertEquals(listOf("MyApp-main/MyApp-main"), contents.projects.map { it.relativePath })
        assertEquals(ImportableKind.EXTERNAL, contents.projects.single().kind)
        assertTrue(contents.projects.single().path.resolve("app/src/main/java/A.java").exists())
        assertFalse(contents.root.resolve("MyApp-main.zip").exists(), "the inner archive is removed once unpacked")
    }

    @Test
    fun aZipWithTheSameNameInsideItselfIsHandled() {
        // What a re-zipped download looks like: CodeAssist-main.zip holding CodeAssist-main.zip holding the project.
        val inner = zipBytes(project)
        val middle = zipBytes(listOf("App.zip" to inner))
        val contents = assertNotNull(extract(zipFile(listOf("App.zip" to middle))))
        assertEquals(1, contents.projects.size)
        assertTrue(contents.projects.single().path.resolve("settings.gradle.kts").exists())
    }

    @Test
    fun aZipWithAProjectInItIsNotOpenedFurther() {
        val outer = zipFile(
            text("p/settings.gradle" to "", "p/app/src/main/java/A.java" to "class A {}") +
                listOf("p/docs/sample.zip" to zipBytes(text("x/settings.gradle" to ""))),
        )
        val contents = assertNotNull(extract(outer))
        assertEquals(listOf("p"), contents.projects.map { it.relativePath })
        assertTrue(contents.root.resolve("p/docs/sample.zip").exists(), "the project's own archive stays as it was")
    }

    @Test
    fun anArchiveUnderASourceFolderIsAResourceNotAWrapper() {
        val outer = zipFile(listOf("lib/src/main/assets/data.zip" to zipBytes(project)))
        val contents = assertNotNull(extract(outer))
        assertTrue(contents.projects.isEmpty())
        assertTrue(contents.root.resolve("lib/src/main/assets/data.zip").exists())
    }

    @Test
    fun aFileNamedZipThatIsNotOneIsLeftAlone() {
        val contents = assertNotNull(extract(zipFile(text("notes/readme.zip" to "just text"))))
        assertTrue(contents.projects.isEmpty())
        assertTrue(contents.root.resolve("notes/readme.zip").exists())
    }

    @Test
    fun nestingStopsAtTheLayerLimit() {
        var bytes = zipBytes(project)
        repeat(ProjectArchives.MAX_NESTED_LAYERS + 1) { bytes = zipBytes(listOf("w.zip" to bytes)) }
        val contents = assertNotNull(extract(zipFile(listOf("w.zip" to bytes))))
        assertTrue(contents.projects.isEmpty(), "a zip nested deeper than the limit is not chased forever")
    }

    @Test
    fun aZipWithNonUtf8NamesIsStillAZip() {
        // A machine whose file names are not UTF-8 (a bare POSIX locale) cannot hold the accented name at all.
        if (runCatching { dir.resolve("Caf\u00e9") }.isFailure) return
        val legacy = Charset.forName("IBM437")
        val archive = zipFile(
            text(
                "p/settings.gradle" to "",
                "p/src/main/java/Caf\u00e9.java" to "class Cafe {}",
            ),
            legacy,
        )
        val contents = assertNotNull(extract(archive), "a legacy-code-page zip is read, not reported as 'not a zip'")
        assertEquals(listOf("p"), contents.projects.map { it.relativePath })
        assertTrue(contents.root.resolve("p/src/main/java/Caf\u00e9.java").exists())
    }

    @Test
    fun aFileThatIsNotAZipIsStillNull() {
        val file = dir.resolve("plain.zip").also { Files.writeString(it, "not a zip") }
        assertNull(extract(file))
    }

    @Test
    fun macResourceForkCopiesAndWindowsMetadataAreLeftBehind() {
        val contents = assertNotNull(
            extract(
                zipFile(
                    text(
                        "p/settings.gradle" to "",
                        "p/app/src/main/java/A.java" to "class A {}",
                        "p/app/src/main/java/._A.java" to "binary fork",
                        "p/Thumbs.db" to "x",
                        "p/app/desktop.ini" to "x",
                    ),
                ),
            ),
        )
        val root = contents.root
        assertTrue(root.resolve("p/app/src/main/java/A.java").exists())
        assertFalse(root.resolve("p/app/src/main/java/._A.java").exists(), "a ._ copy would be compiled as source")
        assertFalse(root.resolve("p/Thumbs.db").exists())
        assertFalse(root.resolve("p/app/desktop.ini").exists())
    }
}
