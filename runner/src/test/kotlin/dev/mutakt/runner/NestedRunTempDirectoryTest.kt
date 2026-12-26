package dev.mutakt.runner

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files

class NestedRunTempDirectoryTest {
    @Test
    fun `opening a custom temp parent reclaims an abandoned fork only while it still owns the directory`(@TempDir dir: File) {
        val prepared = dir.resolve("prepared").apply { mkdirs() }
        for (reassigned in listOf(false, true)) {
            val parent = Files.createDirectory(dir.resolve("forks-$reassigned").toPath())
            val old = RunTempDirectories(parent).create()
            val payload = Files.writeString(old.resolve("payload"), "old data")
            val ledger = requireNotNull(RunTempDirectories.ledgerFor(parent))
            val record = Files.newDirectoryStream(ledger).use { it.single() }
            val fields = record.fileName.toString().split('_').toMutableList()
            // The recorded PID now belongs to a newer process.
            fields[2] = "1"
            val stale = Files.move(record, record.resolveSibling(fields.joinToString("_")))
            if (reassigned) {
                val token = fields.last()
                val replacement = (if (token.first() == 'a') "b" else "a") + token.drop(1)
                assertTrue(RunTempDirectories.writeToken(old, replacement))
            }

            NestedRunTempDirectory.open(listOf("-Djava.io.tmpdir=$parent"), dir, prepared).use { fork ->
                assertEquals(parent, fork.directory.parentFile.toPath())
                assertFalse(Files.exists(stale))
                assertEquals(reassigned, Files.exists(payload))
            }
        }
    }

    @Test
    fun `the nested build keeps the outer runner's directory when the parent is unchanged`(@TempDir dir: File) {
        val prepared = dir.resolve("outer/run").apply { mkdirs() }
        val existing = prepared.resolve("outer-data").apply { writeText("owned by the runner") }
        // mutakt-test.init.gradle loads this class by name and calls its public static entry point.
        val selector = Class.forName("dev.mutakt.runner.NestedRunTempDirectory")
        val open = selector.getMethod("open", List::class.java, File::class.java, File::class.java)
        for (args in listOf(listOf("-ea"), listOf("-Djava.io.tmpdir=outer/../outer"))) {
            val selected = open.invoke(null, args, dir, prepared) as NestedRunTempDirectory
            selected.use { run ->
                assertEquals(prepared, run.directory)
                assertTrue(run.matches(listOf("-Djava.io.tmpdir=outer/run"), dir))
                assertFalse(run.matches(args, dir))
            }
            assertEquals("owned by the runner", existing.readText())
        }
    }

    @Test
    fun `the last tmpdir in worker arguments isolates each fork under the user's directory`(@TempDir dir: File) {
        val prepared = dir.resolve("prepared").apply { mkdirs() }
        val parent = dir.resolve("custom tmp")
        dir.resolve("worker.args").writeText("\"-Djava.io.tmpdir=custom tmp\"", nativeCharset)
        val args = listOf("-Djava.io.tmpdir=ignored", "@worker.args")

        val firstDir = NestedRunTempDirectory.open(args, dir, prepared).use { first ->
            assertEquals(parent, first.directory.parentFile)
            val payload = first.directory.resolve("data").apply { writeText("first fork") }
            val secondDir = NestedRunTempDirectory.open(args, dir, prepared).use { second ->
                assertEquals(parent, second.directory.parentFile)
                assertNotEquals(first.directory, second.directory)
                assertFalse(second.directory.resolve("data").exists())
                val effectiveArgs = args + "-Djava.io.tmpdir=${second.directory.absolutePath}"
                assertTrue(second.matches(effectiveArgs, dir))
                assertFalse(first.matches(effectiveArgs, dir))
                second.directory
            }
            assertFalse(secondDir.exists())
            assertEquals("first fork", payload.readText())
            first.directory
        }
        assertFalse(firstDir.exists())
        assertTrue(parent.isDirectory)
        assertTrue(prepared.isDirectory)
        assertFalse(dir.resolve("ignored").exists())
    }

    @Test
    fun `an unencodable user directory leaves the prepared directory in use`(@TempDir dir: File) {
        // A JVM property can contain an unpaired surrogate even on a UTF-8 system.
        val names = listOf("é", "한", "🧪", "\uD800").filterNot(nativeCharset.newEncoder()::canEncode)
        assertTrue(names.isNotEmpty())
        val prepared = dir.resolve("prepared").apply { mkdirs() }
        for (name in names) {
            NestedRunTempDirectory.open(listOf("-Djava.io.tmpdir=$name"), dir, prepared).use { run ->
                assertEquals(prepared, run.directory)
            }
        }
        assertTrue(prepared.isDirectory)
    }
}
