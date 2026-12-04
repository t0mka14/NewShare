package org.example.updater

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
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
        val backup = root.resolve("app.backup")
        tree(backup, "x")
        val trash = root.resolve(".app.backup.trash-id1")
        // Deleting the file inside fails (an open handle on Windows, a permission on POSIX): the
        // delete stops halfway, exactly the crash-like state the rule exists for.
        val failingDelete = Replacer(
            UpdaterLog(root.resolve("log")), newId = { "id1" },
            delete = { p -> if (p.fileName.toString() == "file") throw java.io.IOException("in use") else Files.delete(p) },
        )

        failingDelete.discard(backup)

        assertFalse(Files.exists(backup), "the meaningful name is gone at once")
        assertTrue(Files.exists(trash.resolve("sub/file")), "what could not be deleted stays as trash")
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
    fun `a restore whose second rename fails puts the target back`(@TempDir root: Path) {
        val target = root.resolve("app")
        val backup = root.resolve("app.backup")
        tree(target, "new")
        tree(backup, "old")
        val failing = Replacer(
            UpdaterLog(root.resolve("log")), newId = { "id1" },
            move = { from, to ->
                if (from == backup) throw java.io.IOException("refused")
                Files.move(from, to, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            },
        )

        org.junit.jupiter.api.assertThrows<java.io.IOException> { failing.restore(target, backup) }

        assertEquals("new", target.resolve("sub/file").readText(), "never nothing under the name")
        assertEquals("old", backup.resolve("sub/file").readText())
        assertEquals(listOf("app", "app.backup"), children(root))
    }

    @Test
    fun `trash names are hidden siblings`(@TempDir root: Path) {
        assertEquals(root.resolve(".Recita.app.trash-abc"), replacer(root, "abc").trashPathFor(root.resolve("Recita.app")))
    }
}
