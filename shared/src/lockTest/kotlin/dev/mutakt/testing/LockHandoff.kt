package dev.mutakt.testing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.io.IOException
import java.nio.channels.ClosedChannelException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.TimeUnit

internal typealias TryLock = (FileChannel, Long, Long, Boolean) -> FileLock?

/** [link]에 [target]을 가리키는 디렉터리 링크를 만듦. Windows는 관리자 권한 없이 되는 junction, 그 밖은 심볼릭 링크. */
internal fun createDirectoryLink(link: File, target: File): Boolean =
    if (System.getProperty("os.name").startsWith("Windows")) {
        ProcessBuilder("cmd", "/c", "mklink", "/J", link.path, target.path).redirectErrorStream(true).start().waitFor() == 0
    } else {
        runCatching { Files.createSymbolicLink(link.toPath(), target.toPath()) }.isSuccess
    }

/** Swap the parent after locking, while the original handle is still open even on Windows. */
internal fun checkReplacedLockFile(dir: File, empty: Boolean = false, acquire: (File, TryLock) -> AutoCloseable?) {
    val original = File(dir, "original").apply { check(mkdir()) }
    val alias = File(dir, "active")
    assumeTrue(createDirectoryLink(alias, original), "cannot create a directory link")
    val file = File(alias, "run.lock")
    val replacement = if (empty) "" else "xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx"
    val held = acquire(file) { channel, position, size, shared ->
        checkNotNull(channel.tryLock(position, size, shared)).also {
            Files.delete(alias.toPath())
            check(alias.mkdir())
            file.writeText(replacement)
        }
    }
    held.use { assertNull(it) }
    assertEquals(replacement, file.readText())
    assertEquals(36L, File(original, file.name).length(), "the original must contain a UUID")
    assertEquals(if (empty) 0L else 36L, file.length())
    checkNotNull(acquire(file, FileChannel::tryLock)).close()
}

internal fun checkLockFailures(dir: File, acquire: (File, TryLock) -> AutoCloseable?) {
    val file = File(dir, "retry.lock")
    val unavailable = IOException("lock service unavailable")
    lateinit var attempted: FileChannel
    val fail: TryLock = { channel, _, _, _ ->
        attempted = channel
        throw unavailable
    }

    // A fresh channel has no owner to protect. Its failure must not leak a handle.
    assertSame(unavailable, assertThrows(IOException::class.java) { acquire(file, fail) })
    check(!attempted.isOpen)

    // The channel retained after an overlap must survive a transient error on retry.
    FileChannel.open(file.toPath(), READ, WRITE).use { local ->
        local.lock(0, Long.MAX_VALUE, false).use {
            check(acquire(file, FileChannel::tryLock) == null)
            assertSame(unavailable, assertThrows(IOException::class.java) { acquire(file, fail) })
            check(attempted.isOpen)
        }
    }

    // Model an asynchronous close after locking, before verifying the name. Never reuse that handle.
    assertThrows(ClosedChannelException::class.java) {
        acquire(file) { channel, position, size, shared ->
            assertSame(attempted, channel)
            checkNotNull(channel.tryLock(position, size, shared)).also { channel.close() }
        }
    }
    checkNotNull(acquire(file, FileChannel::tryLock)).close()
}

/**
 * The first failed attempt must keep its channel open even if the next owner is in another JVM.
 * On POSIX, closing that channel would also release the first byte locked by unrelated code here.
 */
internal fun checkLockHandoff(dir: File, acquire: (File) -> AutoCloseable?) {
    val file = File(dir, "handoff.lock").apply { createNewFile() }
    val ready = File(dir, "ready")
    val log = File(dir, "probe.log")
    FileChannel.open(file.toPath(), READ, WRITE).use { local ->
        local.lock(0, Long.MAX_VALUE, false).use { check(acquire(file) == null) }
        local.lock(0, 1, false).use {
            val child = ProcessBuilder(
                File(System.getProperty("java.home"), "bin/java").path,
                "-cp", System.getProperty("java.class.path"), HandoffProbe::class.java.name, file.path, ready.path,
            ).redirectErrorStream(true).redirectOutput(log).start()
            try {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
                while (!ready.exists() && child.isAlive && System.nanoTime() < deadline) Thread.sleep(20)
                check(ready.exists()) { "Lock probe did not start: ${log.readText()}" }
                check(acquire(file) == null) { "Acquired the other JVM's lock" }
                if (System.getProperty("os.name").startsWith("Windows")) {
                    // Windows keeps the byte locks when a different handle closes. The retained
                    // handle also protects the name while another JVM has the lock.
                    assertThrows(IOException::class.java) { Files.move(file.toPath(), File(dir, "moved").toPath()) }
                }
                child.outputStream.close()
                check(child.waitFor(60, TimeUnit.SECONDS) && child.exitValue() == 0) { log.readText() }
            } finally {
                if (child.isAlive) child.destroyForcibly().waitFor()
            }
        }
    }
    checkNotNull(acquire(file)) { "Still locked after both owners released the file" }.close()
}

internal object HandoffProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        FileChannel.open(File(args[0]).toPath(), READ, WRITE).use { external ->
            external.lock(Long.MAX_VALUE - 1, 1, false).use {
                Files.createFile(File(args[1]).toPath())
                System.`in`.read()
                check(external.tryLock(0, 1, false) == null) { "A failed attempt released the first byte" }
            }
        }
    }
}
