package dev.mutakt.runner

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class DiagnosticTailTest {
    @Test
    fun `interrupted close releases the diagnostic stream and restores the interrupt`() {
        val reading = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val input = object : InputStream() {
            override fun read(): Int {
                reading.countDown()
                closed.await()
                return -1
            }

            override fun close() = closed.countDown()
        }
        val tail = DiagnosticTail(input)
        try {
            assertTrue(reading.await(5, TimeUnit.SECONDS), "diagnostic reader did not start")
            Thread.currentThread().interrupt()
            tail.close()
            assertTrue(Thread.interrupted(), "close lost its caller's interrupt")
            assertEquals(0L, closed.count, "close left the reader blocked")
        } finally {
            Thread.interrupted()
            input.close()
            tail.close()
        }
    }
}
