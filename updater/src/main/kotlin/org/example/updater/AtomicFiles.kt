package org.example.updater

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * Crash-safe small-file writes for the updater's control files (`installed.json`,
 * `update_pending.json`): temp sibling → `force(true)` → atomic rename → fsync of the directory.
 * A reader therefore sees either the old file or the complete new one, never a torn write.
 *
 * **macOS durability limit (accepted).** On macOS `force(true)` is `fsync(2)`, not
 * `fcntl(F_FULLFSYNC)`. That hands the data to the drive but does not flush the drive's own write
 * cache. So:
 * - It covers what this file guards against: the updater crashing, being killed, or the kernel
 *   panicking mid-update. After any of those, the data and renames that were issued are on disk.
 * - It does not cover a sudden power loss while the drive's cache still holds unwritten data. Then
 *   a later write can land before an earlier one. In the worst case the marker is lost while a
 *   rename survives, or the reverse.
 * - APFS is copy-on-write and commits metadata in transactions, so after such a power loss each
 *   file is either its old or its new version, never torn. Of the reorderings this allows:
 *   - A marker that survives without the rename is handled: it blacklists nothing.
 *   - A rename that survives without the marker is **not** recovered. The backup then reads as
 *     stale and is deleted, so the new component stays even though no launch confirmed it.
 *
 * That last case needs a double failure: a power cut during the seconds of a swap, while the
 * drive's cache is still unflushed, on a machine without a battery. Its remedy is a manual
 * reinstall, which is accepted for the pilot. `F_FULLFSYNC` needs the raw file
 * descriptor, which `FileChannel` does not expose without internal JDK API. It is a documented
 * follow-up, not done here.
 */
internal object AtomicFiles {
    /** Throws on failure; the temp file is removed. */
    fun write(file: Path, text: String) {
        val temp = file.resolveSibling(file.fileName.toString() + ".tmp")
        try {
            FileChannel.open(temp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING).use { channel ->
                val buffer = ByteBuffer.wrap(text.toByteArray())
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(temp) }
            throw e
        }
        file.parent?.let { fsyncDirectory(it) }
    }

    /**
     * Makes renames inside [dir] durable (POSIX: fsync on the directory). Best effort: Windows
     * cannot open a directory as a channel, and a failure here must not abort an update.
     */
    fun fsyncDirectory(dir: Path) {
        runCatching { FileChannel.open(dir, StandardOpenOption.READ).use { it.force(true) } }
    }
}
