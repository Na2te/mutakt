package dev.mutakt.runner

import com.sun.jna.NativeLong
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import com.sun.jna.platform.win32.WinNT
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.UTFDataFormatException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.stream.Stream
import kotlin.system.exitProcess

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
    }
}

/** Exit only after the simulated signal. A missed shutdown cannot leave the test child running. */
internal object SupervisorChild {
    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isEmpty()) exitProcess(125)
        val dir = File(args.single())
        File(dir, "ready").createNewFile()
        val release = File(dir, "release")
        val start = System.nanoTime()
        while (!release.exists()) {
            check(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(15))
            Thread.sleep(10)
        }
    }
}

/** Exercise the supervisor in its own JVM. No group signal leaves the fixture. */
internal object SupervisorSignalFixture {
    @JvmStatic
    fun main(args: Array<String>) {
        val directory = File(args[0])
        val linux = when {
            args[3] != "drain" -> null
            Platform.isLinux() -> LinuxProcesses.instance
            else -> object : LinuxProcesses {
                override fun prctl(option: Int, second: NativeLong, third: NativeLong, fourth: NativeLong, fifth: NativeLong) = 0
                override fun waitpid(pid: Int, status: Pointer?, options: Int) = -1
            }
        }
        val api = object : PosixProcesses {
            override fun setsid(): Int {
                val group = if (Platform.isLinux()) PosixProcesses.instance.setsid() else ProcessHandle.current().pid().toInt()
                if (linux != null) WaitingHelper.start(File(directory, "helper.pid"))
                return group
            }

            override fun kill(pid: Int, signal: Int): Int {
                println("signal $signal to $pid")
                return args[2].toInt()
            }
        }
        val stopped = CompletableFuture<Int>()
        val supervisor = ProcessSupervisor(api, linux) {
            check(stopped.complete(it))
            File(directory, "release").createNewFile()
        }
        supervisor.run(arrayOf(File(directory, "command.bin").path, args[1]), System.`in`)
        exitProcess(stopped.get(5, TimeUnit.SECONDS))
    }
}

class ProcessTreeTest {
    private abstract class StubProcess : Process() {
        var closedPipe = false
        override fun pid() = 321L
        override fun getInputStream(): InputStream = InputStream.nullInputStream()
        override fun getErrorStream(): InputStream = InputStream.nullInputStream()
        override fun getOutputStream(): OutputStream = object : OutputStream() {
            override fun write(b: Int) = error("unexpected launch")
            override fun close() { closedPipe = true }
        }
        override fun waitFor(): Int = error("unbounded wait")
        override fun destroy() = error("expected force")
        override fun exitValue() = 137
    }

    private val java = File(ProcessHandle.current().info().command().get())
    private val child = listOf(java.path, "-Dmutakt.argument=two words", "-XshowSettings:properties", "-version")
    private val options = mapOf(
        "JAVA_TOOL_OPTIONS" to "-Dmutakt.tool=restored",
        "JDK_JAVA_OPTIONS" to "",
        "_JAVA_OPTIONS" to "-Dmutakt.underscore=restored",
    )

    private val controlledChild = listOf(java.path, "-cp", System.getProperty("java.class.path"), SupervisorChild::class.java.name)

    private val posix = object : PosixProcesses {
        override fun setsid() = ProcessHandle.current().pid().toInt()
        override fun kill(pid: Int, signal: Int): Int = error("unexpected group signal")
    }

    private fun writeCommand(dir: File, command: List<String>) {
        DataOutputStream(File(dir, "command.bin").outputStream()).use { data ->
            repeat(3) { data.writeUTF("") }
            data.writeInt(command.size)
            for (argument in command) {
                val bytes = argument.toByteArray()
                data.writeInt(bytes.size)
                data.write(bytes)
            }
        }
    }

    private fun supervisor(dir: File, signal: Int, owner: Long = ProcessHandle.current().pid(), drain: Boolean = false): Process {
        val log = File(dir, "supervisor.log")
        writeCommand(dir, if (drain) child else controlledChild + dir.path)
        val arguments = listOfNotNull(
            System.getProperty("mutakt.testCoverageAgent"), "-cp", System.getProperty("java.class.path"),
            SupervisorSignalFixture::class.java.name, dir.path, owner.toString(), signal.toString(),
            if (drain) "drain" else "wait",
        )
        return ProcessBuilder(listOf(java.path) + writeArgFiles(arguments, dir))
            .redirectErrorStream(true).redirectOutput(log).start()
    }

    @Test
    fun `a refused group signal invalidates a successful child after draining helpers`(@TempDir dir: File) {
        val process = supervisor(dir, -1, drain = true)
        val log = File(dir, "supervisor.log")
        try {
            process.outputStream.write(1)
            process.outputStream.flush()
            assertTrue(process.waitFor(30, TimeUnit.SECONDS))
            assertEquals("0", File(dir, "exit-code.txt").readText())
            assertEquals(125, process.exitValue(), log.readText())
            assertTrue("signal 9 to -${process.pid()}" in log.readLines(), log.readText())
            WaitingHelper.assertStopped(File(dir, "helper.pid"))
            val error = assertThrows(IllegalStateException::class.java) { ProcessTree(process, null, posix).close() }
            assertTrue("could not terminate the test process group" in error.message!!)
        } finally {
            process.destroyForcibly().waitFor()
        }
    }

    @Test
    fun `control EOF and owner loss each signal a running child exactly once`(@TempDir dir: File) {
        val owner = ProcessBuilder(java.path, "-cp", System.getProperty("java.class.path"), WaitingHelper::class.java.name).start()
        try {
            for (cause in listOf("eof", "owner")) {
                val run = File(dir, cause).apply { mkdir() }
                val process = supervisor(run, 0, owner.pid())
                val log = File(run, "supervisor.log")
                try {
                    process.outputStream.write(1)
                    process.outputStream.flush()
                    val start = System.nanoTime()
                    while (!File(run, "ready").exists()) {
                        assertTrue(process.isAlive && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(20)) { log.readText() }
                        Thread.sleep(10)
                    }
                    if (cause == "eof") process.outputStream.close() else owner.destroyForcibly().waitFor()
                    assertTrue(process.waitFor(30, TimeUnit.SECONDS), cause)
                    assertEquals(1, process.exitValue(), log.readText())
                    assertEquals("0", File(run, "exit-code.txt").readText(), cause)
                    assertEquals(listOf("signal 9 to -${process.pid()}"), log.readLines().filter { it.startsWith("signal ") })
                    ProcessTree(process, null, posix).close()
                } finally {
                    process.destroyForcibly().waitFor()
                }
            }
        } finally {
            owner.destroyForcibly().waitFor()
        }
    }

    @Test
    fun `supervision must be established before reading the launch byte`(@TempDir dir: File) {
        val args = arrayOf(File(dir, "missing.bin").path, ProcessHandle.current().pid().toString())
        val input = byteArrayOf(1).inputStream()
        val denied = object : PosixProcesses by posix {
            override fun setsid() = -1
        }
        val session = assertThrows(IllegalStateException::class.java) {
            ProcessSupervisor(denied, null) { error("unexpected exit") }.run(args, input)
        }
        assertTrue("cannot create test process group" in session.message!!)
        val linux = object : LinuxProcesses {
            override fun prctl(option: Int, second: NativeLong, third: NativeLong, fourth: NativeLong, fifth: NativeLong): Int {
                assertEquals(36, option)
                assertEquals(listOf(1L, 0L, 0L, 0L), listOf(second, third, fourth, fifth).map { it.toLong() })
                return -1
            }
            override fun waitpid(pid: Int, status: Pointer?, options: Int) = error("unexpected waitpid")
        }
        val adoption = assertThrows(IllegalStateException::class.java) {
            ProcessSupervisor(posix, linux) { error("unexpected exit") }.run(args, input)
        }
        assertTrue("cannot supervise orphaned" in adoption.message!!)
        val owner = ProcessBuilder(java.path, "-version").start()
        assertTrue(owner.waitFor(10, TimeUnit.SECONDS))
        args[1] = owner.pid().toString()
        val exits = mutableListOf<Int>()
        ProcessSupervisor(posix, null, exits::add).run(args, input)
        assertEquals(listOf(1), exits)
        assertEquals(1, input.available())
    }

    @Test
    fun `a supervisor without a process group rejects EOF and forwards a failing child status`(@TempDir dir: File) {
        val args = arrayOf(File(dir, "command.bin").path)
        val exits = mutableListOf<Int>()
        ProcessSupervisor(null, null, exits::add).run(args, InputStream.nullInputStream())
        assertEquals(listOf(1), exits)
        writeCommand(dir, controlledChild)
        ProcessSupervisor(null, null, exits::add).run(args, byteArrayOf(1).inputStream())
        assertEquals(listOf(1, 125), exits)
        assertEquals("125", File(dir, "exit-code.txt").readText())
    }

    @Test
    fun `a broken launch pipe preserves a secondary supervisor termination error`() {
        val supervisor = object : StubProcess() {
            override fun getOutputStream(): OutputStream = throw IOException("launch failed")
            override fun destroyForcibly(): Process = throw IllegalStateException("cleanup failed")
        }
        val failure = assertThrows(IOException::class.java) { ProcessTree.launch(null) { supervisor } }
        assertEquals("launch failed", failure.message)
        assertEquals("cleanup failed", failure.suppressed.single().message)
    }

    @Test
    fun `oversized environment and truncated command data never launch a child`(@TempDir dir: File) {
        assertThrows(UTFDataFormatException::class.java) {
            ProcessTree.start(java, child, dir.toPath(), ProcessBuilder.Redirect.DISCARD,
                mapOf("JAVA_TOOL_OPTIONS" to "a".repeat(65536))).close()
        }
        val command = File(dir, "command.bin")
        command.writeBytes(byteArrayOf(0, 5, 1))
        assertThrows(EOFException::class.java) {
            ProcessSupervisor(null, null) { error("unexpected exit") }.run(arrayOf(command.path), byteArrayOf(1).inputStream())
        }
        assertFalse(File(dir, "exit-code.txt").exists())
    }

    @Test
    fun `a stuck supervisor triggers a bounded fallback and both failures invalidate the result`() {
        fun close(signalResult: Int, exited: Boolean, message: String?) {
            val events = mutableListOf<String>()
            val child = object : ProcessHandle by ProcessHandle.current() {
                override fun destroyForcibly() = events.add("descendant")
            }
            val process = object : StubProcess() {
                override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
                    assertEquals(TimeUnit.SECONDS, unit)
                    events.add("wait $timeout")
                    return timeout == 5L && exited
                }
                override fun isAlive() = true
                override fun descendants(): Stream<ProcessHandle> = Stream.of(child)
                override fun destroyForcibly(): Process = apply { events.add("supervisor") }
            }
            val api = object : PosixProcesses by posix {
                override fun kill(pid: Int, signal: Int): Int {
                    events.add("kill $pid $signal")
                    return signalResult
                }
            }
            val tree = ProcessTree(process, null, api)
            if (message == null) tree.close() else {
                val failure = assertThrows(IllegalStateException::class.java) { tree.close() }
                assertTrue(message in failure.message!!)
            }
            assertEquals(listOf("wait 7", "descendant", "kill -321 9", "supervisor", "wait 5"), events)
        }
        close(0, true, null)
        close(-1, true, "could not terminate")
        close(0, false, "did not exit")
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `Windows job failures identify the failed call and release only acquired handles`() {
        val job = WinNT.HANDLE(Pointer.createConstant(101L))
        val process = WinNT.HANDLE(Pointer.createConstant(102L))
        for (failure in listOf("CreateJobObject", "SetInformationJobObject", "OpenProcess", "AssignProcessToJobObject",
            "TerminateJobObject", "QueryInformationJobObject")) {
            val closed = mutableListOf<WinNT.HANDLE>()
            var launched: Process? = null
            val api = object : JobApi {
                override fun CreateJobObjectW(attributes: Pointer?, name: WString?) = job.takeUnless { failure == "CreateJobObject" }
                override fun SetInformationJobObject(job: WinNT.HANDLE, type: Int, info: Structure, size: Int): Boolean {
                    assertEquals(9, type)
                    assertEquals(0x2000, (info as ExtendedJobLimits).limits.flags)
                    return failure != "SetInformationJobObject"
                }
                override fun OpenProcess(access: Int, inherit: Boolean, pid: Int): WinNT.HANDLE? {
                    assertEquals(Triple(0x0101, false, launched?.pid()?.toInt() ?: 71), Triple(access, inherit, pid))
                    return process.takeUnless { failure == "OpenProcess" }
                }
                override fun AssignProcessToJobObject(job: WinNT.HANDLE, process: WinNT.HANDLE) = failure != "AssignProcessToJobObject"
                override fun TerminateJobObject(job: WinNT.HANDLE, exitCode: Int) =
                    failure != "TerminateJobObject" && failure != "AssignProcessToJobObject"
                override fun QueryInformationJobObject(job: WinNT.HANDLE, type: Int, info: Structure, size: Int, length: Pointer?) =
                    failure != "QueryInformationJobObject"
                override fun CloseHandle(handle: WinNT.HANDLE) = closed.add(handle)
            }
            val error = if (failure == "AssignProcessToJobObject") {
                try {
                    val assignment = assertThrows(IllegalStateException::class.java) {
                        ProcessTree.launch(WindowsJob(api)) {
                            ProcessBuilder(java.path, "-cp", System.getProperty("java.class.path"), WaitingHelper::class.java.name)
                                .start().also { launched = it }
                        }
                    }
                    assertTrue("TerminateJobObject" in assignment.suppressed.single().message!!)
                    assertTrue(launched!!.waitFor(5, TimeUnit.SECONDS))
                    assignment
                } finally {
                    launched?.destroyForcibly()?.waitFor()
                }
            } else if (failure == "QueryInformationJobObject") {
                val supervisor = object : StubProcess() {}
                val active = WindowsJob(api)
                active.assign(71)
                val query = assertThrows(IllegalStateException::class.java) { ProcessTree(supervisor, active, null).close() }
                assertTrue(supervisor.closedPipe)
                query
            } else assertThrows(IllegalStateException::class.java) { WindowsJob(api).use { it.assign(71) } }
            assertTrue("mutakt: $failure:" in error.message!!, failure)
            val expected = when (failure) {
                "CreateJobObject" -> emptyList()
                "SetInformationJobObject", "OpenProcess" -> listOf(job)
                else -> listOf(process, job)
            }
            assertEquals(expected, closed, failure)
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `Windows forwards child exit 125 without reporting a group cleanup failure`(@TempDir dir: File) {
        ProcessTree.start(java, controlledChild, dir.toPath(), ProcessBuilder.Redirect.DISCARD, emptyMap()).use { tree ->
            assertTrue(tree.process.waitFor(30, TimeUnit.SECONDS))
            assertEquals(125, tree.process.exitValue())
            assertEquals("125", File(dir, "exit-code.txt").readText())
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
