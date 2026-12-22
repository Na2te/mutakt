package dev.mutakt.runner

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLong
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import com.sun.jna.platform.win32.BaseTSD
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.win32.StdCallLibrary
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.streams.toList

/**
 * JVM이 halt/crash로 끝나도 찾을 수 있는 OS 단위로 테스트와 하위 프로세스를 묶음.
 *
 * 사용자 JVM/에이전트를 시작하기 전에 Windows Job 또는 POSIX 프로세스 그룹을 만듦. 단순히 descendants()를
 * 나중에 조회하면 이미 끝난 부모의 자식을 놓침. 감독 JVM에는 사용자 JVM 인자를 넘기지 않음.
 */
internal class ProcessTree(
    val process: Process,
    private val job: WindowsJob?,
    private val posix: PosixProcesses?,
) : AutoCloseable {
    override fun close() {
        runCatching { process.outputStream.close() }
        job?.close()
        var groupFailed = false
        if (posix != null && !process.waitFor(7, TimeUnit.SECONDS)) {
            // A stuck supervisor still must not keep its descendants alive.
            val descendants = process.descendants().use { it.toList() }
            descendants.forEach { it.destroyForcibly() }
            groupFailed = posix.kill(-process.pid().toInt(), 9) != 0
        }
        if (process.isAlive) process.destroyForcibly()
        check(process.waitFor(5, TimeUnit.SECONDS)) { "mutakt: test supervisor did not exit" }
        // Windows forwards the child's own exit status. Only the POSIX supervisor reserves this value.
        if (posix != null) check(!groupFailed && process.exitValue() != GROUP_CLEANUP_FAILED) {
            "mutakt: could not terminate the test process group; refusing to use the test result"
        }
    }

    companion object {
        fun start(java: File, command: List<String>, runDir: Path, output: ProcessBuilder.Redirect,
                  environment: Map<String, String>): ProcessTree {
            val commandFile = runDir.resolve("command.bin").toFile()
            val javaEnvironment = listOf("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")
            val inherited = ProcessBuilder().environment() + environment
            DataOutputStream(BufferedOutputStream(commandFile.outputStream())).use { data ->
                javaEnvironment.forEach { name -> data.writeUTF(inherited[name] ?: "") }
                data.writeInt(command.size)
                command.forEach { arg ->
                    val bytes = arg.toByteArray(Charsets.UTF_8)
                    data.writeInt(bytes.size)
                    data.write(bytes)
                }
            }
            val args = writeArgFiles(listOf(
                "-cp", System.getProperty("java.class.path"), ProcessTreeMain::class.java.name,
                commandFile.absolutePath, ProcessHandle.current().pid().toString(),
            ), runDir.toFile())
            val job = if (Platform.isWindows()) WindowsJob() else null
            return launch(job) {
                ProcessBuilder(listOf(java.path) + args).redirectErrorStream(true).redirectOutput(output)
                    .apply {
                        environment().putAll(environment)
                        javaEnvironment.forEach { environment().remove(it) }
                    }.start()
            }
        }

        internal fun launch(job: WindowsJob?, start: () -> Process): ProcessTree {
            val posix = if (job == null) PosixProcesses.instance else null
            var process: Process? = null
            try {
                process = start()
                job?.assign(process.pid())
                // Job에 넣기 전에는 테스트를 시작하지 않음. 러너가 이 사이에 죽으면 파이프 EOF로 감독도 끝남.
                process.outputStream.write(1)
                process.outputStream.flush()
                return ProcessTree(process, job, posix)
            } catch (failure: Throwable) {
                // An unassigned supervisor is outside the job even if closing the job succeeds.
                runCatching { job?.close() }.onFailure(failure::addSuppressed)
                runCatching { process?.destroyForcibly() }.onFailure(failure::addSuppressed)
                throw failure
            }
        }
    }
}

private const val GROUP_CLEANUP_FAILED = 125

/** 별도 JVM에서 실행함. 부모가 강제로 끝나도 POSIX 그룹에 남은 프로세스를 정리함. */
internal object ProcessTreeMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val posix = if (Platform.isWindows()) null else PosixProcesses.instance
        val linux = if (Platform.isLinux()) LinuxProcesses.instance else null
        ProcessSupervisor(posix, linux, System::exit).run(args, System.`in`)
    }
}

internal class ProcessSupervisor(
    private val posix: PosixProcesses?,
    private val linux: LinuxProcesses?,
    private val stop: (Int) -> Unit,
) {
    private var terminating = false

    fun run(args: Array<String>, control: InputStream) {
        val commandFile = File(args[0])
        val group = ProcessHandle.current().pid().toInt()
        if (posix != null) {
            check(posix.setsid() == group) { "mutakt: cannot create test process group" }
            if (linux != null) {
                // Detached Gradle daemons and double-forked helpers are adopted here when their parent exits.
                check(linux.prctl(36, NativeLong(1), NativeLong(0), NativeLong(0), NativeLong(0)) == 0) {
                    "mutakt: cannot supervise orphaned test processes"
                }
            }
            val owner = ProcessHandle.of(args[1].toLong())
            if (!owner.isPresent) return stop(1)
            owner.get().onExit().thenRun { terminatePosix(group, posix) }
        }
        if (control.read() != 1) return stop(1)
        val restoredEnvironment = mutableMapOf<String, String>()
        val command = DataInputStream(BufferedInputStream(commandFile.inputStream())).use { data ->
            listOf("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS").forEach { name ->
                data.readUTF().takeIf { it.isNotEmpty() }?.let { restoredEnvironment[name] = it }
            }
            List(data.readInt()) {
                val bytes = ByteArray(data.readInt())
                data.readFully(bytes)
                bytes.toString(Charsets.UTF_8)
            }
        }
        val child = ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.INHERIT)
            .redirectError(ProcessBuilder.Redirect.INHERIT).apply { environment().putAll(restoredEnvironment) }.start()
        // PIPE를 닫아 Gradle Test처럼 available() == 0, read() == -1이 되게 함. Windows NUL과는 다름.
        child.outputStream.close()
        if (posix != null) thread(isDaemon = true, name = "mutakt-supervisor-control") {
            control.read() // EOF when the runner closes or disappears.
            terminatePosix(group, posix)
        }
        val exit = child.waitFor()
        File(commandFile.parentFile, "exit-code.txt").writeText(exit.toString())
        if (posix != null) terminatePosix(group, posix) else if (exit != 0) stop(exit)
    }

    @Synchronized
    private fun terminatePosix(group: Int, api: PosixProcesses) {
        // Owner exit, control EOF and child exit can race. Only one may signal the group.
        if (terminating) return
        terminating = true
        try {
            if (linux != null) {
                ProcessCleanup().drainLinuxChildren(ProcessHandle.current(), linux)
            }
        } finally {
            // A successful SIGKILL also terminates this supervisor. A failed one must invalidate any published result.
            stop(if (api.kill(-group, 9) == 0) 1 else GROUP_CLEANUP_FAILED)
        }
    }
}

internal class ProcessCleanup(
    private val nanoTime: () -> Long = System::nanoTime,
    private val sleep: (Long) -> Unit = Thread::sleep,
) {
    fun drainLinuxChildren(supervisor: ProcessHandle, linux: LinuxProcesses) {
        // The final process-group signal follows even if adopted children outlive the deadline.
        await {
            val descendants = supervisor.descendants().use { it.toList() }
            descendants.forEach { it.destroyForcibly() }
            // Only positive waitpid results consumed an adopted child. Zero means one is still running.
            while (linux.waitpid(-1, null, 1) > 0) { }
            // A helper may have forked again since we took the first snapshot.
            supervisor.descendants().use { it.count() } == 0L
        }
    }

    fun awaitWindowsJob(activeProcesses: () -> Int) {
        check(await { activeProcesses() == 0 }) { "mutakt: test processes did not exit after terminating their job" }
    }

    /** Compare elapsed time so a signed nanoTime wrap cannot end cleanup early. */
    private fun await(finished: () -> Boolean): Boolean {
        val started = nanoTime()
        do {
            if (finished()) return true
            sleep(10)
        } while (nanoTime() - started < TimeUnit.SECONDS.toNanos(5))
        return false
    }
}

internal interface LinuxProcesses : Library {
    fun prctl(option: Int, second: NativeLong, third: NativeLong, fourth: NativeLong, fifth: NativeLong): Int
    fun waitpid(pid: Int, status: Pointer?, options: Int): Int

    companion object {
        val instance: LinuxProcesses by lazy { Native.load(Platform.C_LIBRARY_NAME, LinuxProcesses::class.java) }
    }
}

internal interface PosixProcesses : Library {
    fun setsid(): Int
    fun kill(pid: Int, signal: Int): Int

    companion object {
        val instance: PosixProcesses by lazy { Native.load(Platform.C_LIBRARY_NAME, PosixProcesses::class.java) }
    }
}

internal interface JobApi : StdCallLibrary {
    fun OpenProcess(access: Int, inherit: Boolean, pid: Int): WinNT.HANDLE?
    fun CloseHandle(handle: WinNT.HANDLE): Boolean
    fun CreateJobObjectW(attributes: Pointer?, name: WString?): WinNT.HANDLE?
    fun SetInformationJobObject(job: WinNT.HANDLE, type: Int, info: Structure, size: Int): Boolean
    fun AssignProcessToJobObject(job: WinNT.HANDLE, process: WinNT.HANDLE): Boolean
    fun TerminateJobObject(job: WinNT.HANDLE, exitCode: Int): Boolean
    fun QueryInformationJobObject(job: WinNT.HANDLE, type: Int, info: Structure, size: Int, length: Pointer?): Boolean
}

@Structure.FieldOrder("processTime", "jobTime", "flags", "minWorkingSet", "maxWorkingSet", "activeProcesses", "affinity", "priority", "scheduling")
internal class JobLimits : Structure() {
    @JvmField var processTime = 0L
    @JvmField var jobTime = 0L
    @JvmField var flags = 0x2000 // JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE; no BREAKAWAY flags.
    @JvmField var minWorkingSet = BaseTSD.SIZE_T()
    @JvmField var maxWorkingSet = BaseTSD.SIZE_T()
    @JvmField var activeProcesses = 0
    @JvmField var affinity = BaseTSD.ULONG_PTR()
    @JvmField var priority = 0
    @JvmField var scheduling = 0
}

@Structure.FieldOrder("limits", "io", "processMemory", "jobMemory", "peakProcessMemory", "peakJobMemory")
internal class ExtendedJobLimits : Structure() {
    @JvmField var limits = JobLimits()
    @JvmField var io = WinNT.IO_COUNTERS()
    @JvmField var processMemory = BaseTSD.SIZE_T()
    @JvmField var jobMemory = BaseTSD.SIZE_T()
    @JvmField var peakProcessMemory = BaseTSD.SIZE_T()
    @JvmField var peakJobMemory = BaseTSD.SIZE_T()
}

@Structure.FieldOrder("userTime", "kernelTime", "periodUserTime", "periodKernelTime", "pageFaults", "total", "active", "terminated")
internal class JobAccounting : Structure() {
    @JvmField var userTime = 0L
    @JvmField var kernelTime = 0L
    @JvmField var periodUserTime = 0L
    @JvmField var periodKernelTime = 0L
    @JvmField var pageFaults = 0
    @JvmField var total = 0
    @JvmField var active = 0
    @JvmField var terminated = 0
}

internal class WindowsJob(private val api: JobApi = Native.load("kernel32", JobApi::class.java)) : AutoCloseable {
    private val handle = checkNotNull(api.CreateJobObjectW(null, null)) { "mutakt: CreateJobObject: ${Native.getLastError()}" }

    init {
        val limits = ExtendedJobLimits()
        if (!api.SetInformationJobObject(handle, 9, limits, limits.size())) {
            val error = Native.getLastError()
            api.CloseHandle(handle)
            error("mutakt: SetInformationJobObject: $error")
        }
    }

    fun assign(pid: Long) {
        val process = checkNotNull(api.OpenProcess(0x0100 or 0x0001, false, pid.toInt())) {
            "mutakt: OpenProcess: ${Native.getLastError()}"
        }
        try {
            check(api.AssignProcessToJobObject(handle, process)) { "mutakt: AssignProcessToJobObject: ${Native.getLastError()}" }
        } finally {
            api.CloseHandle(process)
        }
    }

    override fun close() {
        try {
            check(api.TerminateJobObject(handle, 1)) { "mutakt: TerminateJobObject: ${Native.getLastError()}" }
            val accounting = JobAccounting()
            ProcessCleanup().awaitWindowsJob {
                check(api.QueryInformationJobObject(handle, 1, accounting, accounting.size(), null)) {
                    "mutakt: QueryInformationJobObject: ${Native.getLastError()}"
                }
                accounting.active
            }
        } finally {
            api.CloseHandle(handle)
        }
    }
}
