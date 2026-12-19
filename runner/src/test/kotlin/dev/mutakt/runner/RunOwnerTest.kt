package dev.mutakt.runner

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.Optional

class RunOwnerTest {
    private val current = ProcessHandle.current()

    @Test
    fun `malformed ids cannot authorize cleanup or select an unrelated process`() {
        for (pid in listOf("", "invalid", "0", "-1", "+1", "01", "9223372036854775808")) {
            assertTrue(ownerAlive(pid, "1") { error("looked up malformed pid $pid") }, pid)
        }
    }

    @Test
    fun `an absent owner and an owner exiting during lookup both allow cleanup`() {
        assertFalse(ownerAlive("123", "x") { pid -> assertEquals(123L, pid); null })
        val exited = object : ProcessHandle by current {
            override fun isAlive() = false
        }
        assertFalse(ownerAlive("123", "x") { exited })
    }

    @Test
    fun `a live process is protected if either start time is unknown`() {
        assertTrue(ownerAlive(current.pid().toString(), "x"))
        val hidden = object : ProcessHandle by current {
            override fun info() = object : ProcessHandle.Info by current.info() {
                override fun startInstant(): Optional<Instant> = Optional.empty()
            }
        }
        assertTrue(ownerAlive("123", "1") { hidden })
    }

    @Test
    fun `pid reuse has a one second boundary in both directions`() {
        val pid = current.pid().toString()
        val start = current.info().startInstant().orElseThrow().toEpochMilli()
        for (offset in listOf(-1000L, -999L, 0L, 999L, 1000L)) {
            assertEquals(offset in -999L..999L, ownerAlive(pid, (start + offset).toString()), "offset $offset")
        }
    }
}
