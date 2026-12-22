package dev.mutakt.runner

import com.sun.jna.NativeLong
import com.sun.jna.Pointer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.stream.Stream

class ProcessCleanupTest {
    @Test
    fun `the two cleanup loops wait across nanoTime wrap but stop exactly at five seconds`() {
        val second = TimeUnit.SECONDS.toNanos(1)
        val start = Long.MAX_VALUE - second
        fun checkPolls(finishOn: Int, expected: Boolean) {
            val clock = ArrayDeque(listOf(start, start + 1, Long.MIN_VALUE, Long.MIN_VALUE + 4 * second - 2,
                Long.MIN_VALUE + 4 * second - 1))
            val sleeps = mutableListOf<Long>()
            var polls = 0
            val cleanup = ProcessCleanup(clock::removeFirst, sleeps::add)
            fun await() = cleanup.awaitWindowsJob { if (++polls == finishOn) 0 else 1 }
            if (expected) await() else {
                val error = assertThrows(IllegalStateException::class.java, ::await)
                assertTrue("did not exit" in error.message!!)
            }
            assertEquals(minOf(finishOn, 4), polls)
            assertEquals(List(if (expected) finishOn - 1 else 4) { 10L }, sleeps)
        }
        checkPolls(1, true)
        checkPolls(4, true)
        checkPolls(5, false)
    }

    @Test
    fun `adopted processes are drained until waitpid reports zero or no children`() {
        val killed = mutableListOf<String>()
        fun child(name: String): ProcessHandle = object : ProcessHandle by ProcessHandle.current() {
            override fun destroyForcibly(): Boolean = killed.add(name)
        }
        val snapshots = ArrayDeque(listOf(listOf(child("first"), child("second")), listOf(child("new")),
            listOf(child("new")), emptyList()))
        val supervisor = object : ProcessHandle by ProcessHandle.current() {
            override fun descendants(): Stream<ProcessHandle> = snapshots.removeFirst().stream()
        }
        val results = ArrayDeque(listOf(81, 82, 0, 83, -1))
        val linux = object : LinuxProcesses {
            override fun prctl(option: Int, second: NativeLong, third: NativeLong, fourth: NativeLong, fifth: NativeLong) =
                error("unexpected prctl")

            override fun waitpid(pid: Int, status: Pointer?, options: Int): Int {
                assertEquals(Triple(-1, null, 1), Triple(pid, status, options))
                return results.removeFirst()
            }
        }
        val sleeps = mutableListOf<Long>()
        val cleanup = ProcessCleanup({ 0L }) {
            sleeps.add(it)
            assertEquals(listOf(83, -1), results.toList())
            assertEquals(listOf("first", "second"), killed)
        }
        cleanup.drainLinuxChildren(supervisor, linux)
        assertEquals(listOf(10L), sleeps)
        assertTrue(results.isEmpty())
        assertEquals(listOf("first", "second", "new"), killed)
        assertTrue(snapshots.isEmpty())
        assertEquals(listOf("first", "second", "new"), killed)
    }
}

/** Isolate waitpid and descendant cleanup from the Gradle worker. No group signal leaves the fixture. */
internal object RefusedGroupSignal {
    @JvmStatic
    fun main(args: Array<String>) {
        val group = ProcessHandle.current().pid().toInt()
        check(PosixProcesses.instance.setsid() == group)
        val pid = File(args.single(), "helper.pid")
        WaitingHelper.start(pid)
        val refused = object : PosixProcesses {
            override fun setsid(): Int = error("the session is already established")

            override fun kill(pid: Int, signal: Int): Int {
                println("signal $signal to $pid")
                return -1
            }
        }
        ProcessTreeMain.terminatePosix(group, refused)
    }
}

class ProcessTreeTest {
    private val java = File(ProcessHandle.current().info().command().get())
    private val child = listOf(java.path, "-Dmutakt.argument=two words", "-XshowSettings:properties", "-version")
    private val options = mapOf(
        "JAVA_TOOL_OPTIONS" to "-Dmutakt.tool=restored",
        "JDK_JAVA_OPTIONS" to "",
        "_JAVA_OPTIONS" to "-Dmutakt.underscore=restored",
    )

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `the supervisor drains its children and exits even when the final group signal fails`(@TempDir dir: File) {
        val log = File(dir, "supervisor.log")
        val arguments = listOfNotNull(
            System.getProperty("mutakt.testCoverageAgent"), "-cp", System.getProperty("java.class.path"),
            RefusedGroupSignal::class.java.name, dir.path,
        )
        val process = ProcessBuilder(listOf(java.path) + writeArgFiles(arguments, dir))
            .redirectErrorStream(true).redirectOutput(log).start()
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS))
            assertEquals(1, process.exitValue(), log.readText())
            assertTrue("signal 9 to -${process.pid()}" in log.readLines(), log.readText())
            WaitingHelper.assertStopped(File(dir, "helper.pid"))
        } finally {
            process.destroyForcibly().waitFor()
        }
    }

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
