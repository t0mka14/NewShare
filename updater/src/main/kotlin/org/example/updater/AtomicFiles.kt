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
