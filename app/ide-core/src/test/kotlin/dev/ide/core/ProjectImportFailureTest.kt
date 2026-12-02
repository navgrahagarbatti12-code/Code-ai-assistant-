package dev.ide.core

import dev.ide.core.project.ProjectManager
import dev.ide.testkit.withTempDir
import org.junit.jupiter.api.Test
import java.nio.file.Files
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A folder that cannot be imported says why, instead of leaving the picker to guess. */
class ProjectImportFailureTest {

    @Test
    fun aFolderWithNoBuildFilesSaysSo() {
        withTempDir("import-failure") { root ->
            val manager = ProjectManager.desktop(root.resolve("projects"))
            val folder = root.resolve("notes")
            Files.createDirectories(folder)
            Files.writeString(folder.resolve("readme.txt"), "hi")

            assertNull(manager.importExternalProject(folder))
            val reason = assertNotNull(manager.importFailure)
            assertTrue(reason.contains("No Gradle build files"), "the reason names what is missing: $reason")
        }
    }
}
