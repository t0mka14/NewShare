package org.example.updater

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Comparator
import java.util.UUID
import java.util.zip.ZipInputStream

/**
 * Backup → replace → rollback file operations for a component's target directory (§9 pt 2).
 *
 * Pure filesystem work, no network and no process, so it is testable against a fake install layout
 * under `@TempDir`. Operates on plain paths so one implementation serves every component; the
 * `InstallLayout` overloads at the bottom are the original single-component API, kept because
 * nothing else needs to change to use them.
 *
 * A backup always sits beside its target as a `.backup` sibling, so `app/` → `app.backup/` keeps
 * the exact name and location [BackupDecision] and the docs already describe.
 *
 * **Nothing is ever deleted under a meaningful name.** A recursive delete is not atomic: a crash
 * halfway leaves a half-deleted tree, and under the name `app/`, `Recita.app` or `app.backup/`
 * that is a bricked install or a corrupt backup that recovery would then restore. Every delete
 * here first renames the tree atomically to a `.<name>.trash-<uuid>` sibling (same directory, so
 * the rename is atomic) and only then deletes it. Leftover trash from a crash is removed at the
 * next start ([cleanTrash]).
 */
class Replacer(
    private val log: UpdaterLog,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    /** Every rename goes through here (atomic, same directory). A seam so tests can make a
     * specific rename fail on any OS, without POSIX permissions. */
    private val move: (from: Path, to: Path) -> Unit = { from, to -> Files.move(from, to, StandardCopyOption.ATOMIC_MOVE) },
    /** Every single-entry delete goes through here; same reason. */
    private val delete: (Path) -> Unit = Files::delete,
) {

    fun backupPathFor(target: Path): Path =
        target.resolveSibling(target.fileName.toString() + ".backup")

    fun trashPathFor(path: Path): Path =
        path.resolveSibling(".${path.fileName}$TRASH_INFIX${newId()}")

    /**
     * Renames [target] out of the way to [backup]. A stale [backup] is discarded first (normally
     * the updater has already done that before writing the marker; this stays defensive).
     * Returns false when there was nothing to move — a first-time install of a component that does
     * not exist yet, which is not an error.
     */
    fun moveAside(target: Path, backup: Path): Boolean {
        if (exists(backup)) discard(backup)
        if (!exists(target)) return false
        target.parent?.let { Files.createDirectories(it) }
        move(target, backup)
        return true
    }

    /**
     * Unzips [payload] into a fresh [target]. Throws on any failure, leaving the caller to roll
     * back — with several components in flight only the caller knows what else must be undone.
     */
    fun install(target: Path, payload: Path) {
        Files.createDirectories(target)
        // ZipInputStream reports garbage as an immediate end-of-stream rather than throwing, so a
        // payload that is not a zip at all unzips "successfully" into nothing. Without this check
        // that silently installs an empty directory and reports success.
        if (unzip(payload, target) == 0) {
            throw IOException("Update package for $target contained no files; refusing to install it")
        }
        markExecutables(target)
    }

    /**
     * Restores [backup] over [target]: target → trash, backup → target, then delete the trash. If
     * the second rename fails the target is put back, so the call never ends with nothing under
     * [target] if it can help it.
     */
    fun restore(target: Path, backup: Path) {
        if (!exists(backup)) return
        var trash: Path? = null
        if (exists(target)) {
            trash = trashPathFor(target)
            move(target, trash)
        }
        try {
            target.parent?.let { Files.createDirectories(it) }
            move(backup, target)
        } catch (e: IOException) {
            if (trash != null) runCatching { move(trash, target) }
            throw e
        }
        trash?.let { deleteTrash(it) }
    }

    /** Removes [path] (file or tree) via an atomic rename to a trash sibling. */
    fun discard(path: Path) {
        if (!exists(path)) return
        val trash = trashPathFor(path)
        move(path, trash)
        deleteTrash(trash)
    }

    /**
     * Deletes leftover `.<name>.trash-*` entries directly inside [dir]. With [ownerName] only those
     * of that one sibling (`.<ownerName>.trash-*`) — used beside the bundle, where other apps' files
     * live. Never throws.
     */
    fun cleanTrash(dir: Path, ownerName: String? = null) {
        if (!Files.isDirectory(dir)) return
        val prefix = ownerName?.let { ".$it$TRASH_INFIX" }
        runCatching {
            Files.list(dir).use { entries ->
                entries.filter { entry ->
                    val name = entry.fileName.toString()
                    if (prefix != null) name.startsWith(prefix) else TRASH_NAME.matches(name)
                }.toList()
            }.forEach { deleteTrash(it) }
        }.onFailure { log.warn("Could not list $dir for leftover trash: ${it.describe()}") }
    }

    private fun deleteTrash(trash: Path) {
        runCatching { deleteRecursively(trash) }
            .onFailure { log.warn("Could not delete $trash (removed at the next start): ${it.describe()}") }
    }

    private fun exists(path: Path) = Files.exists(path, LinkOption.NOFOLLOW_LINKS)

    /**
     * Restores the executable bit that the zip round-trip drops.
     *
     * `java.util.zip.ZipInputStream` cannot read the unix-mode extra field at all, so everything
     * arrives 0644 and `runtime/bin/java` and `ffmpeg` are silently unusable. The rule is
     * hardcoded rather than described by the manifest because it covers every component we ship
     * and one fewer wire field is worth more than the generality.
     */
    private fun markExecutables(root: Path) {
        if (!Files.isDirectory(root)) return
        Files.walk(root).use { stream ->
            stream.filter(Files::isRegularFile).forEach { file ->
                val name = file.fileName.toString()
                val underBin = file.parent?.fileName?.toString() == "bin"
                if (underBin || name == "ffmpeg" || name == "ffmpeg.exe") {
                    runCatching { file.toFile().setExecutable(true, false) }
                        .onFailure { log.warn("Could not mark $file executable: ${it.describe()}") }
                }
            }
        }
    }

    private fun unzip(zipFile: Path, targetDir: Path): Int {
        var filesWritten = 0
        ZipInputStream(Files.newInputStream(zipFile)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val outPath = targetDir.resolve(entry.name).normalize()
                if (!outPath.startsWith(targetDir)) {
                    throw IOException("Zip entry escapes target directory: ${entry.name}")
                }
                if (entry.isDirectory) {
                    Files.createDirectories(outPath)
                } else {
                    outPath.parent?.let { Files.createDirectories(it) }
                    Files.newOutputStream(outPath).use { out -> zip.copyTo(out) }
                    filesWritten++
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        return filesWritten
    }

    /** Only ever called on trash (or on nothing meaningful). Does not follow symlinks. */
    private fun deleteRecursively(dir: Path) {
        if (!exists(dir)) return
        Files.walk(dir).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { delete(it) }
        }
    }

    // -- single-component API (§9's app/ case), expressed on top of the path-based core ---------

    fun backup(layout: InstallLayout) {
        moveAside(layout.appDir, layout.backupDir)
    }

    /** Installs the package into `app/`, rolling back internally on failure so `app/` always ends
     * this call launchable (§11 "replacement failure ⇒ rollback"). */
    fun replace(layout: InstallLayout, updatePackage: Path): Boolean = try {
        install(layout.appDir, updatePackage)
        true
    } catch (e: IOException) {
        log.error("Replacement failed, rolling back to previous app", e)
        if (exists(layout.backupDir)) restore(layout.appDir, layout.backupDir) else discard(layout.appDir)
        false
    }

    fun restoreBackup(layout: InstallLayout) = restore(layout.appDir, layout.backupDir)

    fun deleteBackup(layout: InstallLayout) = discard(layout.backupDir)

    companion object {
        const val TRASH_INFIX = ".trash-"

        /** `.<name>.trash-<id>`. */
        val TRASH_NAME = Regex("""^\..+\.trash-[A-Za-z0-9-]+$""")
    }
}
