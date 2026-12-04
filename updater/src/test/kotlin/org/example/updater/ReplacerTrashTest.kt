package org.example.updater

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.readText

/** Nothing is deleted under a meaningful name: rename to `.<name>.trash-<id>` first, then delete. */
class ReplacerTrashTest {

    private fun replacer(root: Path, id: String = "id1") = Replacer(UpdaterLog(root.resolve("log")), newId = { id })

    private fun tree(dir: Path, text: String) {
        Files.createDirectories(dir.resolve("sub"))
        Files.writeString(dir.resolve("sub/file"), text)
    }

    private fun children(dir: Path) = Files.list(dir).use { s -> s.map { it.fileName.toString() }.filter { it != "log" }.sorted().toList() }

    @Test
    fun `discard renames to trash before deleting, so a failed delete never leaves a half tree under the name`(@TempDir root: Path) {
        assumeTrue(System.getProperty("user.name") != "root", "root ignores directory permissions")
        val backup = root.resolve("app.backup")
        tree(backup, "x")
        val sub = backup.resolve("sub")
        Files.setPosixFilePermissions(sub, PosixFilePermissions.fromString("r-xr-xr-x")) // file inside cannot be deleted
        val trash = root.resolve(".app.backup.trash-id1")
        try {
            replacer(root).discard(backup)

            assertFalse(Files.exists(backup), "the meaningful name is gone at once")
            assertTrue(Files.exists(trash), "what could not be deleted stays as trash")
        } finally {
            Files.setPosixFilePermissions(trash.resolve("sub"), PosixFilePermissions.fromString("rwxr-xr-x"))
        }
        replacer(root).cleanTrash(root)
        assertFalse(Files.exists(trash), "and is removed by the next start's cleanup")
    }

    @Test
    fun `restore swaps the backup in and leaves no trash`(@TempDir root: Path) {
        val target = root.resolve("app")
        val backup = root.resolve("app.backup")
        tree(target, "new")
        tree(backup, "old")

        replacer(root).restore(target, backup)

        assertEquals("old", target.resolve("sub/file").readText())
        assertEquals(listOf("app"), children(root))
    }

    @Test
    fun `moveAside discards a stale backup through the trash`(@TempDir root: Path) {
        val target = root.resolve("app")
        val backup = root.resolve("app.backup")
        tree(target, "current")
        tree(backup, "stale")

        assertTrue(replacer(root).moveAside(target, backup))

        assertEquals("current", backup.resolve("sub/file").readText())
        assertEquals(listOf("app.backup"), children(root))
    }

    @Test
    fun `cleanTrash removes trash only, and with an owner only that owner's`(@TempDir root: Path) {
        listOf(".app.trash-1", ".Recita.app.trash-2", ".Other.app.trash-3", "app", ".hidden", "x.trash-4").forEach {
            Files.createDirectories(root.resolve(it))
        }

        replacer(root).cleanTrash(root, "Recita.app")
        assertFalse(Files.exists(root.resolve(".Recita.app.trash-2")))
        assertTrue(Files.exists(root.resolve(".Other.app.trash-3")))
        assertTrue(Files.exists(root.resolve(".app.trash-1")))

        replacer(root).cleanTrash(root)
        assertEquals(listOf(".hidden", "app", "x.trash-4"), children(root))
    }

    @Test
    fun `trash names are hidden siblings`(@TempDir root: Path) {
        assertEquals(root.resolve(".Recita.app.trash-abc"), replacer(root, "abc").trashPathFor(root.resolve("Recita.app")))
    }
}
