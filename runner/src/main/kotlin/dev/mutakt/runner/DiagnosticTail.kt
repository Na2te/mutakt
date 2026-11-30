package dev.mutakt.runner

import dev.mutakt.jvm.DIAGNOSTIC_ATTEMPT_BYTES
import java.io.InputStream
import kotlin.concurrent.thread

/** Drain all child output while keeping only the last 64 KiB in memory. */
internal class DiagnosticTail(private val input: InputStream) : AutoCloseable {
    private val tail = ByteArray(DIAGNOSTIC_ATTEMPT_BYTES)
    private var next = 0
    private var size = 0
    private val reader = thread(isDaemon = true, name = "mutakt-diagnostic-output") {
        runCatching {
            input.use {
                val buffer = ByteArray(4096)
                while (true) {
                    val count = it.read(buffer)
                    if (count < 0) break
                    synchronized(tail) {
                        for (index in 0 until count) {
                            tail[next] = buffer[index]
                            next = (next + 1) % tail.size
                        }
                        size = minOf(tail.size, size + count)
                    }
                }
            }
        }
    }

    fun bytes(): ByteArray = synchronized(tail) {
        ByteArray(size) { tail[(next - size + it + tail.size) % tail.size] }
    }

    override fun close() {
        var interrupted = false
        try {
            reader.join(5_000)
        } catch (_: InterruptedException) {
            interrupted = true
        } finally {
            if (reader.isAlive) runCatching { input.close() }
            if (interrupted) Thread.currentThread().interrupt()
        }
    }
}
