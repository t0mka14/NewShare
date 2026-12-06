package org.example.updater

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/** What [UpdaterLock.tryAcquire] found. */
sealed interface LockResult {
    /** This process now holds the lock; [UpdaterLock.release] it when done. */
    class Held(val lock: UpdaterLock) : LockResult

    /** Another updater (another process, or — in tests — another holder in this JVM) holds it. */
    data object Busy : LockResult

    /** The lock could not be examined at all (no such directory, read-only volume, a filesystem
     * without locking, ...). Says nothing about whether another updater is running. */
    class Unavailable(val reason: String) : LockResult
}

/**
 * The per-install-dir updater lock, `<install_dir>/updater.lock` ([InstallLayout.lockFile]).
 *
 * Two updaters must never run recovery, swaps or seeding over the same install dir at once — a
 * double-click, or a click while an update is still downloading, would otherwise have two
 * processes renaming `app/` and `app.backup/` under each other. The loser of [tryAcquire] gets
 * [LockResult.Busy]; the winner launches the app exactly once.
 *
 * An OS file lock ([FileChannel.tryLock]: `fcntl` on macOS/Linux, `LockFileEx` on Windows), not a
 * "lock file exists" convention: the OS drops it when the holder dies, however it dies, so a crash
 * or a kill never leaves a stale lock that blocks every later start.
 *
 * **The lock file is never deleted**, not even by [release]. Deleting it would reopen the classic
 * race: A unlinks the file while B already has it open and locked, C then creates a *new* file at
 * the same path and locks that one — B and C both "hold the lock". An empty file left behind is
 * harmless; the lock lives in the open file description, not in the file's existence.
 *
 * **Inheritance.** On Windows and Linux the holder keeps the lock until after it has started the
 * app ([ProcessAppLauncher]) and exits. The app does not inherit it: `fcntl` locks are never
 * inherited across `fork`, the JDK's process launcher closes every descriptor above stderr in the
 * child, and on Windows the JDK opens files with non-inheritable handles. In macOS bundle mode the
 * hand-off is `execv` ([MacExecLauncher]), and `fcntl` locks **do** survive `execv` (they belong
 * to the process, which `execv` keeps) — so there the lock is released just before the hand-off
 * (Bootstrap's `beforeHandOff`). A relaunch through a restored bundle is a full updater run that
 * needs this lock itself, which is the other reason for releasing first.
 *
 * **Same-JVM caveat.** A second [tryAcquire] in the process that already holds the lock reports
 * [LockResult.Busy] (the JDK raises [OverlappingFileLockException]) and closes its channel. With
 * `fcntl`, closing *any* descriptor on the file drops the process's lock at the OS level, though
 * the JDK still records it as held. The updater acquires once per process, so only tests ever do
 * this; they must not expect another *process* to see the lock afterwards. For the same reason
 * nothing else in the updater may open or close `updater.lock`.
 *
 * **Known limitation.** This serialises updater against updater only, not updater against a
 * running (or starting) app: a click while the app is open still runs recovery and a possible
 * update under it. Detecting a running app is out of scope (plan: "an app-running lock").
 */
class UpdaterLock private constructor(
    private val channel: FileChannel,
    private val lock: FileLock,
) {
    @Volatile
    private var released = false

    /** Idempotent and never throws: releases the lock and closes its channel. The file stays. */
    fun release() {
        if (released) return
        released = true
        runCatching { lock.release() }
        runCatching { channel.close() }
    }

    companion object {
        /**
         * Opens (creating if needed) [file] and tries to lock it without waiting. The parent
         * directory must already exist: creating it is the caller's decision, and a missing one is
         * reported as [LockResult.Unavailable], not silently created.
         */
        fun tryAcquire(file: Path): LockResult {
            val channel = try {
                FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            } catch (e: IOException) {
                return LockResult.Unavailable("cannot open $file: ${e.describe()}")
            }
            return try {
                val lock = channel.tryLock()
                if (lock == null) {
                    channel.closeQuietly()
                    LockResult.Busy
                } else {
                    LockResult.Held(UpdaterLock(channel, lock))
                }
            } catch (e: OverlappingFileLockException) {
                channel.closeQuietly()
                LockResult.Busy
            } catch (e: IOException) {
                channel.closeQuietly()
                LockResult.Unavailable("cannot lock $file: ${e.describe()}")
            }
        }

        private fun FileChannel.closeQuietly() {
            runCatching { close() }
        }
    }
}
