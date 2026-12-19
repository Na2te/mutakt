package dev.mutakt.runner

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

class ProcessTreeTest {
    private val java = File(ProcessHandle.current().info().command().get())
    private val child = listOf(java.path, "-Dmutakt.argument=two words", "-XshowSettings:properties", "-version")
    private val options = mapOf(
        "JAVA_TOOL_OPTIONS" to "-Dmutakt.tool=restored",
        "JDK_JAVA_OPTIONS" to "",
        "_JAVA_OPTIONS" to "-Dmutakt.underscore=restored",
    )

    @Test
    fun `the supervisor requires the launch byte and restores the saved child environment`(@TempDir dir: File) {
        val log = File(dir, "child.log")
        ProcessTree.start(java, child, dir.toPath(), ProcessBuilder.Redirect.to(log), options).use { tree ->
            assertTrue(tree.process.waitFor(45, TimeUnit.SECONDS))
        }
        fun assertChildRan(directory: File) {
            assertEquals("0", File(directory, "exit-code.txt").readText())
            val lines = File(directory, "child.log").readLines().map { it.trim() }
            for (expected in listOf("mutakt.argument = two words", "mutakt.tool = restored", "mutakt.underscore = restored")) {
                assertTrue(expected in lines, expected)
            }
        }
        assertChildRan(dir)

        // Replay the launcher's actual command file with three independent control pipes.
        for ((name, permission) in listOf("eof" to null, "wrong" to 2, "allowed" to 1)) {
            val run = File(dir, name).apply { mkdir() }
            val command = File(dir, "command.bin").copyTo(File(run, "command.bin"))
            val arguments = listOfNotNull(
                System.getProperty("mutakt.testCoverageAgent"), "-cp", System.getProperty("java.class.path"),
                ProcessTreeMain::class.java.name, command.path, ProcessHandle.current().pid().toString(),
            )
            val process = ProcessBuilder(listOf(java.path) + writeArgFiles(arguments, run))
                .redirectErrorStream(true).redirectOutput(File(run, "child.log"))
                .apply { options.keys.forEach { environment().remove(it) } }.start()
            try {
                if (permission == null) {
                    process.outputStream.close()
                } else {
                    process.outputStream.write(permission)
                    process.outputStream.flush()
                }
                assertTrue(process.waitFor(45, TimeUnit.SECONDS), name)
                if (permission == 1) {
                    assertChildRan(run)
                } else {
                    assertEquals(1, process.exitValue(), name)
                    assertFalse(File(run, "exit-code.txt").exists(), name)
                    assertFalse(File(run, "child.log").readText().contains("mutakt.argument = two words"), name)
                }
            } finally {
                process.outputStream.close()
                if (process.isAlive) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
            }
        }
    }

    @Test
    fun `a missing supervisor executable reports a launch failure before starting the child`(@TempDir dir: File) {
        val missing = File(dir, "missing-java")
        val failure = assertThrows(IOException::class.java) {
            ProcessTree.start(missing, child, dir.toPath(), ProcessBuilder.Redirect.DISCARD, emptyMap()).close()
        }
        assertTrue(failure.message.orEmpty().contains(missing.name))
        assertFalse(File(dir, "exit-code.txt").exists())
    }
}
