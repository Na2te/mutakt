package dev.mutakt.runner

import dev.mutakt.testing.FileOperations
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.FileInputStream
import java.io.IOException
import java.net.URI
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.DosFileAttributes
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class RunTempDirectoriesTest {
    @TempDir lateinit var base: Path

    @Test
    fun aNameTakenDuringCreationIsNeverReused() {
        var occupied: Path? = null
        val parent = object : Path by base {
            override fun resolve(other: String): Path {
                val candidate = base.resolve(other)
                if (occupied == null) {
                    occupied = Files.createDirectory(candidate)
                    Files.writeString(candidate.resolve("owner"), "other run")
                }
                return candidate
            }
        }
        val run = RunTempDirectories.createShortTempDirectory(parent)
        assertTrue(Files.isDirectory(run))
        val existing = requireNotNull(occupied)
        assertFalse(Files.isSameFile(existing, run))
        assertEquals("other run", Files.readString(existing.resolve("owner")))
        assertTrue(Files.newDirectoryStream(run).use { it.none() })
    }

    @Test
    fun `an unreadable run identity after tagging warns and leaves the directory untracked`() {
        val warnings = mutableListOf<String>()
        val parent = object : Path by base {
            override fun resolve(other: String): Path {
                val child = base.resolve(other)
                if (!RunTempDirectories.SHORT_NAME.matches(other)) return child
                return FileOperations(beforeStat = { throw IOException("attributes unavailable") }).path(child)
            }
        }
        val dirs = RunTempDirectories(parent, warn = warnings::add, warned = AtomicBoolean())
        assertTrue(dirs.tracked)
        val run = dirs.create()
        val real = base.resolve(run.fileName)
        assertTrue(Files.isDirectory(real))
        assertTrue(RunTempDirectories.readToken(real) != null)
        assertEquals(1, warnings.size)
        assertTrue("cannot record run temp folder $real" in warnings.single())
        val ledger = requireNotNull(RunTempDirectories.ledgerFor(base))
        assertTrue(Files.newDirectoryStream(ledger).use { it.none() })
    }

    @Test
    fun `a writable private ledger still requires ownership tokens on run directories`() {
        val archive = URI.create("jar:" + base.resolve("ledger.zip").toUri())
        val options = mapOf("create" to "true", "enablePosixFileAttributes" to "true", "defaultPermissions" to "rwx------")
        FileSystems.newFileSystem(archive, options).use { fs ->
            val root = fs.getPath("/")
            val ledger = requireNotNull(RunTempDirectories.ledgerFor(root))
            val dirs = RunTempDirectories(root)
            assertTrue(Files.isDirectory(ledger) && Files.isWritable(ledger))
            assertFalse(dirs.tracked)
            val run = dirs.create()
            assertTrue(Files.isDirectory(run))
            assertNull(RunTempDirectories.readToken(run))
            assertTrue(Files.newDirectoryStream(ledger).use { it.none() })
            dirs.release(run)
            assertFalse(Files.exists(run))
        }
    }

    @Test
    fun `a file system without user attributes cannot prove ownership of a run`() {
        val archive = URI.create("jar:" + base.resolve("runs.zip").toUri())
        FileSystems.newFileSystem(archive, mapOf("create" to "true")).use { fs ->
            val run = Files.createDirectory(fs.getPath("/run"))
            assertFalse(RunTempDirectories.writeToken(run, "0123456789abcdef".repeat(2)))
            assertNull(RunTempDirectories.readToken(run))
            deleteUnsharedReadOnlyEntry(run, attributes(run))
            assertTrue(Files.isDirectory(run))
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `an interrupted cleanup preserves the interrupt and leaves the locked file for a retry`() {
        val file = Files.writeString(base.resolve("busy"), "test")
        FileInputStream(file.toFile()).use {
            val result = FutureTask {
                val removed = RunTempDirectories.deleteUntil(file, System.nanoTime() + TimeUnit.SECONDS.toNanos(15))
                removed to Thread.currentThread().isInterrupted
            }
            val worker = Thread(result, "cleanup-test").apply { start() }
            try {
                val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (worker.state != Thread.State.TIMED_WAITING && !result.isDone && System.nanoTime() < limit) Thread.sleep(1)
                assertEquals(Thread.State.TIMED_WAITING, worker.state)
                worker.interrupt()
                assertEquals(false to true, result.get(5, TimeUnit.SECONDS))
                assertTrue(Files.exists(file))
            } finally {
                worker.interrupt()
                worker.join(5_000)
            }
        }
        assertTrue(RunTempDirectories.deleteUntil(file, RunTempDirectories.deadlineAfterOneSecond()))
        assertFalse(Files.exists(file))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `an additional hard link prevents treating the file as private to the run`() {
        val original = Files.writeString(base.resolve("original"), "resource")
        assertEquals(1, WindowsFiles.linkCount(original))
        val alias = Files.createLink(base.resolve("link"), original)
        assertEquals(2, WindowsFiles.linkCount(original))
        assertEquals(2, WindowsFiles.linkCount(alias))
        Files.setAttribute(original, "dos:readonly", true)
        try {
            deleteUnsharedReadOnlyEntry(alias, attributes(alias))
            assertTrue(Files.isSameFile(original, alias))
            assertTrue(Files.readAttributes(original, DosFileAttributes::class.java).isReadOnly)
        } finally {
            Files.setAttribute(original, "dos:readonly", false)
        }
        val stale = attributes(alias)
        Files.delete(alias)
        deleteUnsharedReadOnlyEntry(alias, stale)
        assertNull(WindowsFiles.linkCount(alias))
        assertEquals(1, WindowsFiles.linkCount(original))
    }

    private fun attributes(entry: Path) =
        Files.readAttributes(entry, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `read-only deletion reports the actual outcome and preserves the other hard link`() {
        val original = Files.writeString(base.resolve("original"), "keep")
        val alias = Files.createLink(base.resolve("alias"), original)
        Files.setAttribute(original, "dos:readonly", true)
        try {
            // A volume without native read-only deletion may leave the alias in place.
            val deleted = WindowsFiles.deleteIgnoringReadOnly(alias)
            assertEquals(Files.notExists(alias, LinkOption.NOFOLLOW_LINKS), deleted)
            assertFalse(WindowsFiles.deleteIgnoringReadOnly(base.resolve("missing")))
            assertEquals("keep", Files.readString(original))
            assertTrue(Files.readAttributes(original, DosFileAttributes::class.java).isReadOnly)
        } finally {
            Files.setAttribute(original, "dos:readonly", false)
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a volume without native read-only deletion falls back for nested files`() {
        val folder = Files.createDirectory(base.resolve("old"))
        val entry = Files.createFile(folder.resolve("private"))
        Files.setAttribute(entry, "dos:readonly", true)
        val attempts = mutableListOf<Path>()
        deleteWithoutFollowingLinks(folder) { path ->
            attempts.add(path)
            false
        }
        assertEquals(listOf(entry), attempts)
        assertTrue(Files.notExists(folder))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `legacy cleanup removes private read-only files and directories and leaves reparse points alone`() {
        val file = Files.createFile(base.resolve("private"))
        val directory = Files.createDirectory(base.resolve("empty"))
        for (entry in listOf(file, directory)) {
            Files.setAttribute(entry, "dos:readonly", true)
            val original = attributes(entry)
            // NTFS junctions are reported as other directories. Creating a real symlink can require elevation.
            for (symbolic in listOf(true, false)) {
                val link = object : BasicFileAttributes by original {
                    override fun isSymbolicLink() = symbolic
                    override fun isOther() = !symbolic
                }
                deleteUnsharedReadOnlyEntry(entry, link)
                assertTrue(Files.readAttributes(entry, DosFileAttributes::class.java).isReadOnly)
            }
            deleteUnsharedReadOnlyEntry(entry, original)
            assertTrue(Files.notExists(entry))
        }
    }

    @Test
    fun `short run names always use four base 36 digits starting with a nonzero decimal digit`() {
        val format = Regex("[1-9][0-9a-z]{3}")
        repeat(128) {
            val name = RunTempDirectories.createShortTempDirectory(base).fileName.toString()
            assertTrue(format.matches(name), name)
        }
    }

    @Test
    fun `releasing a run removes its own record and keeps a concurrent run`() {
        val dirs = RunTempDirectories(base)
        val first = dirs.create()
        val second = dirs.create()
        val ledger = requireNotNull(RunTempDirectories.ledgerFor(base))
        dirs.release(first)
        assertFalse(Files.exists(first))
        assertTrue(Files.isDirectory(second))
        val remaining = Files.newDirectoryStream(ledger).use { it.single() }
        assertEquals(second.fileName.toString(), remaining.fileName.toString().substringBefore('_'))
    }

    @Test
    fun `a file at the ledger path is preserved and disables tracking`() {
        val path = requireNotNull(RunTempDirectories.ledgerFor(base))
        Files.writeString(path, "unrelated")
        val dirs = RunTempDirectories(base)
        assertFalse(dirs.tracked)
        val run = dirs.create()
        assertTrue(Files.isDirectory(run))
        dirs.release(run)
        assertFalse(Files.exists(run))
        assertEquals("unrelated", Files.readString(path))
    }

    @Test
    fun `a record from an earlier process requires both the directory identity and its token`() {
        assumeTrue(ProcessHandle.current().info().startInstant().isPresent)
        val dirs = RunTempDirectories(base)
        val ledger = requireNotNull(RunTempDirectories.ledgerFor(base))
        fun reclaim(change: (MutableList<String>) -> Unit): Path {
            val run = dirs.create()
            val file = Files.writeString(run.resolve("result"), "data")
            val record = Files.newDirectoryStream(ledger).use { it.single() }
            val parts = record.fileName.toString().split('_').toMutableList()
            // Same PID, but a start time long before the current process.
            parts[2] = "1"
            change(parts)
            val stale = Files.move(record, record.resolveSibling(parts.joinToString("_")))
            dirs.reclaimAbandoned()
            assertFalse(Files.exists(stale))
            return file
        }
        fun changed(value: String) = value.replaceFirstChar { if (it == '0') '1' else '0' }
        val differentDirectory = reclaim { it[4] = changed(it[4]) }
        val differentToken = reclaim { it[5] = changed(it[5]) }
        assertEquals("data", Files.readString(differentDirectory))
        assertEquals("data", Files.readString(differentToken))
        assertFalse(Files.exists(reclaim {}))
    }

    @Test
    fun `a stale record can never authorize deleting a regular file`() {
        assumeTrue(ProcessHandle.current().info().startInstant().isPresent)
        val dirs = RunTempDirectories(base)
        val run = dirs.create()
        val ledger = requireNotNull(RunTempDirectories.ledgerFor(base))
        val record = Files.newDirectoryStream(ledger).use { it.single() }
        val parts = record.fileName.toString().split('_').toMutableList()
        // Even if all other ownership checks agree, cleanup is restricted to run directories.
        Files.delete(run)
        Files.writeString(run, "keep")
        assertTrue(RunTempDirectories.writeToken(run, parts[5]))
        parts[2] = "1"
        parts[4] = requireNotNull(RunTempDirectories.identity(run))
        val stale = Files.move(record, record.resolveSibling(parts.joinToString("_")))

        dirs.reclaimAbandoned()

        assertFalse(Files.exists(stale))
        assertTrue(Files.isRegularFile(run))
        assertEquals("keep", Files.readString(run))
    }

    @Test
    fun `an extra field invalidates an otherwise matching stale record`() {
        assumeTrue(ProcessHandle.current().info().startInstant().isPresent)
        val dirs = RunTempDirectories(base)
        val run = dirs.create()
        val work = Files.writeString(run.resolve("result"), "keep")
        val ledger = requireNotNull(RunTempDirectories.ledgerFor(base))
        val record = Files.newDirectoryStream(ledger).use { it.single() }
        val parts = record.fileName.toString().split('_').toMutableList()
        parts[2] = "1"
        val malformed = Files.move(record, record.resolveSibling(parts.joinToString("_") + "_extra"))

        dirs.reclaimAbandoned()

        assertTrue(Files.exists(malformed))
        assertEquals("keep", Files.readString(work))
    }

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
