package dev.mutakt.runner

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class RunTempDirectoriesTest {
    @TempDir lateinit var base: Path

    @Test
    fun `an unreadable owner id cannot turn a running test into an abandoned one`() {
        val dirs = RunTempDirectories(base)
        val run = dirs.create()
        val work = Files.writeString(run.resolve("in-progress"), "running")
        val ledger = requireNotNull(RunTempDirectories.ledgerFor(base))
        val record = Files.newDirectoryStream(ledger).use { it.single() }
        val parts = record.fileName.toString().split('_').toMutableList()
        assertEquals(ProcessHandle.current().pid().toString(), parts[1])
        parts[1] = "invalid"
        Files.move(record, record.resolveSibling(parts.joinToString("_")))

        RunTempDirectories(base).reclaimAbandoned()

        assertTrue(Files.exists(work), "reclaimed a live directory after losing its owner id")
        assertEquals("running", Files.readString(work))
    }

    @Test
    fun `tokens must have exactly 32 hexadecimal digits`() {
        val valid = "0123456789abcdef".repeat(2)
        assertTrue(RunTempDirectories.writeToken(base, valid))
        assertEquals(valid, RunTempDirectories.readToken(base))
        for (bad in listOf(valid.drop(1), valid + "0", "x".repeat(32))) {
            assertFalse(RunTempDirectories.writeToken(base, bad), bad)
            assertNull(RunTempDirectories.readToken(base), bad)
        }
    }

    @Test
    fun `a remote record and malformed entries never authorize local cleanup`() {
        val dirs = RunTempDirectories(base)
        val run = dirs.create()
        val ledger = requireNotNull(RunTempDirectories.ledgerFor(base))
        val record = Files.newDirectoryStream(ledger).use { it.single() }
        val parts = record.fileName.toString().split('_').toMutableList()
        parts[2] = "1"
        parts[3] = "otherHost"
        val remote = Files.move(record, record.resolveSibling(parts.joinToString("_")))
        val malformed = listOf("short", "notarun_1_2_3_4_${parts[5]}", "1abc_1_2_3_4_bad")
            .map { Files.createFile(ledger.resolve(it)) }
        dirs.reclaimAbandoned()
        assertTrue(Files.isDirectory(run))
        assertTrue(Files.exists(remote))
        assertTrue(malformed.all { Files.exists(it) })
    }
}
