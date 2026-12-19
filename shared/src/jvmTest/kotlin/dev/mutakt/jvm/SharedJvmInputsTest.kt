package dev.mutakt.jvm

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files

class SharedJvmInputsTest {
    private fun tokens(input: String) = javaArgumentFileTokens(input.toByteArray(), Charsets.UTF_8)

    @Test
    fun quotedEscapesAndContinuedLinesFollowTheJavaLauncher() {
        assertEquals(listOf("head\n\r\t\u000cztail", "ab\"cd"), tokens("\"head\\n\\r\\t\\f\\ztail\" 'ab\"cd'"))
        assertEquals(listOf("ab", "a", "b", "c", "d"), tokens("\"a\\\r\n \t\u000c b\" a\tb\u000cc\rd\n"))
        assertEquals(listOf("한 글", "abc", "def end"), tokens("\"한 글\" 'abc\ndef' end"))
        val eof = if (File.separatorChar == '\\') "first" else "first\u001asecond"
        assertEquals(listOf(eof), tokens("first\u001asecond"))
    }

    @Test
    fun onlyCompletedFragmentsSurviveCommentsAndEndOfFile() {
        assertEquals(listOf("shownnext", "word"), tokens("\"shown\"ignore# rest\nnext word"))
        assertEquals(listOf("next"), tokens("discard#ignore\nnext"))
        val block = "x".repeat(4096)
        assertEquals(listOf(block + "rest"), tokens(block + "suffix# ignored\nrest"))
        assertEquals(listOf(block + "goodmore"), tokens("\"" + block + "good\"suffix# removed\nmore"))
        assertEquals(listOf("unterminated"), tokens("\"unterminated"))
        assertEquals(listOf(""), tokens("\"\"\n"))
        for (unfinished in listOf("\"\"", "\"escape\\", "\"continued\\\n  ", "# comment")) {
            assertEquals(emptyList<String>(), tokens(unfinished), unfinished)
        }
    }

    @Test
    fun cleanupOnlyRemovesRegularDigestLogsInsideTheCrashDirectory(@TempDir work: File) {
        val dir = crashLogDirectory(work).toFile()
        clearCrashLogs(work)
        assertFalse(dir.exists())
        dir.writeText("occupied")
        clearCrashLogs(work)
        assertEquals("occupied", dir.readText())
        assertTrue(dir.delete())
        assertTrue(dir.mkdir())
        val digest = "a".repeat(64) + ".log"
        val log = File(dir, digest).apply { writeText("old") }
        val folder = File(dir, "b".repeat(64) + ".log").apply { mkdir() }
        val retained = listOf(
            File(dir, "a.log"), File(dir, "C".repeat(64) + ".log"), File(dir, "other.txt"),
            File(folder, digest), File(work, digest),
        )
        retained.forEach { it.writeText("keep") }
        clearCrashLogs(work)
        assertFalse(log.exists())
        retained.forEach { assertEquals("keep", it.readText(), it.name) }
        assertNull(crashLogCollision(work, listOf(File(work, "crashes-old/log"), File(dir, "../other"))))
        val alias = File(work, "subdir/../crashes/output")
        assertEquals(alias, crashLogCollision(work, listOf(File(work, "safe"), alias, dir)))
        assertEquals(dir, crashLogCollision(work, listOf(dir)))
    }

    @Test
    @DisabledOnOs(OS.WINDOWS) // Creating symbolic links can require additional privileges on Windows.
    fun cleanupDoesNotFollowLinksToOtherDirectoriesOrFiles(@TempDir work: File) {
        val other = File(work, "outside").apply { mkdir() }
        val name = "f".repeat(64) + ".log"
        val saved = File(other, name).apply { writeText("keep") }
        val dir = crashLogDirectory(work)
        Files.createSymbolicLink(dir, other.toPath())
        clearCrashLogs(work)
        assertEquals("keep", saved.readText())
        Files.delete(dir)
        Files.createDirectory(dir)
        val link = Files.createSymbolicLink(dir.resolve(name), saved.toPath())
        clearCrashLogs(work)
        assertTrue(Files.isSymbolicLink(link))
        assertEquals("keep", saved.readText())
    }
}
