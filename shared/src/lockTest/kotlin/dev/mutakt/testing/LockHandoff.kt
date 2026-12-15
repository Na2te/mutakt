package dev.mutakt.testing

import org.junit.jupiter.api.Assertions.assertThrows
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.TimeUnit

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
