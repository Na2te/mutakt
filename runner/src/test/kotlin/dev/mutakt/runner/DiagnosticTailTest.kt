package dev.mutakt.runner

import dev.mutakt.jvm.DIAGNOSTIC_ATTEMPT_BYTES
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class DiagnosticTailTest {
    @Test
    fun `the last bytes of child output stay in order across buffer wraps`() {
        val limit = DIAGNOSTIC_ATTEMPT_BYTES
        for (size in listOf(0, 37, limit, limit + 1, 2 * limit + 41)) {
            val input = ByteArray(size) { (it * 31 + it / 239).toByte() }
            val tail = DiagnosticTail(input.inputStream())
            tail.close()
            val expected = input.copyOfRange(maxOf(0, size - limit), size)
            assertArrayEquals(expected, tail.bytes(), "output size $size")
        }
    }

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
