package dev.mutakt.runner

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import com.sun.jna.platform.win32.BaseTSD
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.win32.StdCallLibrary
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * JVM이 halt/crash로 끝나도 찾을 수 있는 OS 단위로 테스트와 하위 프로세스를 묶음.
 *
 * 사용자 JVM/에이전트를 시작하기 전에 Windows Job 또는 POSIX 프로세스 그룹을 만듦. 단순히 descendants()를
 * 나중에 조회하면 이미 끝난 부모의 자식을 놓침. 감독 JVM에는 사용자 JVM 인자를 넘기지 않음.
 */
internal class ProcessTree private constructor(val process: Process, private val job: WindowsJob?) : AutoCloseable {
    override fun close() {
        if (job != null) job.close() else PosixProcesses.instance.kill(-process.pid().toInt(), 9)
        if (process.isAlive) process.destroyForcibly()
        process.waitFor(5, TimeUnit.SECONDS)
    }

    companion object {
        fun start(java: File, command: List<String>, runDir: Path, output: ProcessBuilder.Redirect,
                  environment: Map<String, String>): ProcessTree {
            val commandFile = runDir.resolve("command.bin").toFile()
            val javaEnvironment = listOf("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")
            val inherited = ProcessBuilder().environment() + environment
            DataOutputStream(commandFile.outputStream().buffered()).use { data ->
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
            var process: Process? = null
            try {
                process = ProcessBuilder(listOf(java.path) + args).redirectErrorStream(true).redirectOutput(output)
                    .apply {
                        environment().putAll(environment)
                        javaEnvironment.forEach { environment().remove(it) }
                    }.start()
                job?.assign(process.pid())
                // Job에 넣기 전에는 테스트를 시작하지 않음. 러너가 이 사이에 죽으면 파이프 EOF로 감독도 끝남.
                process.outputStream.use { it.write(1) }
                return ProcessTree(process, job)
            } catch (failure: Throwable) {
                job?.close()
                process?.destroyForcibly()
                throw failure
            }
        }
    }
}

/** 별도 JVM에서 실행함. 부모가 강제로 끝나도 POSIX 그룹에 남은 프로세스를 정리함. */
internal object ProcessTreeMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val commandFile = File(args[0])
        val posix = !Platform.isWindows()
        val group = ProcessHandle.current().pid().toInt()
        if (posix) {
            check(PosixProcesses.instance.setsid() == group) { "mutakt: cannot create test process group" }
            val owner = ProcessHandle.of(args[1].toLong())
            if (!owner.isPresent) exitProcess(1)
            owner.get().onExit().thenRun { PosixProcesses.instance.kill(-group, 9) }
        }
        if (System.`in`.read() != 1) exitProcess(1)
        val restoredEnvironment = mutableMapOf<String, String>()
        val command = DataInputStream(commandFile.inputStream().buffered()).use { data ->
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
        val exit = child.waitFor()
        File(commandFile.parentFile, "exit-code.txt").writeText(exit.toString())
        if (posix) PosixProcesses.instance.kill(-group, 9)
        exitProcess(exit)
    }
}

internal interface PosixProcesses : Library {
    fun setsid(): Int
    fun kill(pid: Int, signal: Int): Int

    companion object {
        val instance: PosixProcesses by lazy { Native.load(Platform.C_LIBRARY_NAME, PosixProcesses::class.java) }
    }
}

private interface JobApi : StdCallLibrary {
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

internal class WindowsJob : AutoCloseable {
    private val api = Native.load("kernel32", JobApi::class.java)
    private val handle = checkNotNull(api.CreateJobObjectW(null, null)) { "mutakt: CreateJobObject: ${Native.getLastError()}" }

    init {
        val limits = ExtendedJobLimits()
        if (!api.SetInformationJobObject(handle, 9, limits, limits.size())) {
            val error = Native.getLastError()
            Kernel32.INSTANCE.CloseHandle(handle)
            error("mutakt: SetInformationJobObject: $error")
        }
    }

    fun assign(pid: Long) {
        val process = checkNotNull(Kernel32.INSTANCE.OpenProcess(0x0100 or 0x0001, false, pid.toInt())) {
            "mutakt: OpenProcess: ${Native.getLastError()}"
        }
        try {
            check(api.AssignProcessToJobObject(handle, process)) { "mutakt: AssignProcessToJobObject: ${Native.getLastError()}" }
        } finally {
            Kernel32.INSTANCE.CloseHandle(process)
        }
    }

    override fun close() {
        try {
            check(api.TerminateJobObject(handle, 1)) { "mutakt: TerminateJobObject: ${Native.getLastError()}" }
            val accounting = JobAccounting()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            do {
                check(api.QueryInformationJobObject(handle, 1, accounting, accounting.size(), null)) {
                    "mutakt: QueryInformationJobObject: ${Native.getLastError()}"
                }
                if (accounting.active == 0) return
                Thread.sleep(10)
            } while (System.nanoTime() < deadline)
            error("mutakt: test processes did not exit after terminating their job")
        } finally {
            Kernel32.INSTANCE.CloseHandle(handle)
        }
    }
}
