package org.example.updater

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * [UpdaterLock] against the real filesystem. A second holder is simulated in-JVM, where the JDK
 * reports it as an [java.nio.channels.OverlappingFileLockException] — the same [LockResult.Busy]
 * another process gets from a `null` [java.nio.channels.FileChannel.tryLock].
 */
class UpdaterLockTest {

    private fun acquire(file: Path): UpdaterLock =
        assertInstanceOf(LockResult.Held::class.java, UpdaterLock.tryAcquire(file)).lock

    @Test
    fun `a second acquire while the lock is held is Busy`(@TempDir dir: Path) {
        val file = dir.resolve("updater.lock")
        val held = acquire(file)
        try {
            assertEquals(LockResult.Busy, UpdaterLock.tryAcquire(file))
        } finally {
            held.release()
        }
    }

    @Test
    fun `the lock can be taken again after release, and the file is kept`(@TempDir dir: Path) {
        val file = dir.resolve("updater.lock")
        acquire(file).release()

        assertTrue(Files.isRegularFile(file), "the lock file is never deleted")
        acquire(file).release()
    }

    @Test
    fun `a Busy attempt does not disturb the holder`(@TempDir dir: Path) {
        val file = dir.resolve("updater.lock")
        val held = acquire(file)
        assertEquals(LockResult.Busy, UpdaterLock.tryAcquire(file))
        assertEquals(LockResult.Busy, UpdaterLock.tryAcquire(file), "still held after the Busy attempt closed its channel")
        held.release()
        acquire(file).release()
    }

    @Test
    fun `release is idempotent`(@TempDir dir: Path) {
        val file = dir.resolve("updater.lock")
        val held = acquire(file)
        held.release()
        held.release()

        val again = acquire(file)
        held.release() // a stale holder's release must not free someone else's lock
        assertEquals(LockResult.Busy, UpdaterLock.tryAcquire(file))
        again.release()
    }

    @Test
    fun `a missing parent directory is Unavailable, and nothing is created`(@TempDir dir: Path) {
        val file = dir.resolve("no-such-dir").resolve("updater.lock")

        val result = UpdaterLock.tryAcquire(file)

        assertInstanceOf(LockResult.Unavailable::class.java, result)
        assertTrue(Files.notExists(file.parent))
    }

    @Test
    fun `a directory where the lock file should be is Unavailable`(@TempDir dir: Path) {
        val file = Files.createDirectories(dir.resolve("updater.lock"))

        val result = UpdaterLock.tryAcquire(file)

        val reason = assertInstanceOf(LockResult.Unavailable::class.java, result).reason
        assertTrue(reason.contains("updater.lock"), reason)
    }
}
