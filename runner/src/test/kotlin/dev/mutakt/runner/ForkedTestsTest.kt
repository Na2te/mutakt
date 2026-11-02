package dev.mutakt.runner

import com.sun.management.HotSpotDiagnosticMXBean
import dev.mutakt.runtime.MutantSwitch.MUTANT_PROPERTY
import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.FileInputStream
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/** [ForkedTestsTest]가 띄우는 가짜 테스트 JVM. 켜진 변이체 번호에 따라 정해진 대로 끝남. */
object FakeTestRun {
    @JvmStatic
    fun main(args: Array<String>) {
        val result = File(args.toList().chunked(2).associate { (name, value) -> name to value }.getValue("--result"))
        when (System.getProperty(MUTANT_PROPERTY)) {
            // JIT 컴파일러가 큰 메서드도 컴파일하는지 알려 줌.
            "jit" -> {
                val hotspot = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean::class.java)
                result.writeText(if (hotspot.getVMOption("DontCompileHugeMethods").value == "false") "1 0" else "0 1")
            }
            "1" -> Thread.sleep(Long.MAX_VALUE)
            "2" -> exitProcess(0)
            "3" -> result.writeText("1 1")
            // 작업 번호를 성공 수 자리에, 번호에 맞는 임시 디렉터리·Gradle 프로퍼티를 받았는지를 실패 수 자리에 적음.
            "4" -> {
                val worker = System.getProperty("mutakt.worker")
                val ownTmpDir = File(System.getProperty("java.io.tmpdir")) == File(result.parentFile, "tmp")
                val gradleWorker = System.getProperty("org.gradle.test.worker") == worker
                Thread.sleep(500)
                result.writeText("$worker ${if (ownTmpDir && gradleWorker) 0 else 1}")
            }
            // 임시 디렉터리 안에 작업 디렉터리 옆의 outside를 가리키는 링크를 남김.
            "5" -> {
                val outside = File(result.parentFile.parentFile.parentFile, "outside")
                val linked = createDirectoryLink(File(System.getProperty("java.io.tmpdir"), "link"), outside)
                result.writeText(if (linked) "1 0" else "0 1")
            }
            // 임시 디렉터리에 표식을 남기고 러너가 끝날 때까지 기다림.
            "6" -> {
                ProcessHandle.current().parent().ifPresent { it.onExit().thenRun { Runtime.getRuntime().halt(1) } }
                File(System.getProperty("java.io.tmpdir"), "marker").writeText("left behind")
                Thread.sleep(Long.MAX_VALUE)
            }
            // 임시 디렉터리가 비어 있었는지 알려 줌.
            "7" -> result.writeText(if (File(System.getProperty("java.io.tmpdir")).list()!!.isEmpty()) "1 0" else "0 1")
            // 하위 프로세스를 띄워 번호를 작업 디렉터리에 남기고 기다림.
            "8" -> {
                val helper = ProcessBuilder(
                    ProcessHandle.current().info().command().get(), "-cp", System.getProperty("java.class.path"),
                    FakeHelper::class.java.name,
                ).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
                File(result.parentFile.parentFile, "helper.pid").writeText(helper.pid().toString())
                Thread.sleep(Long.MAX_VALUE)
            }
            // `test` 태스크에서처럼 표준 입력의 `available()`이 0이고 읽으면 바로 입력 끝이 오는지 알려 줌.
            "9" -> result.writeText(if (System.`in`.available() == 0 && System.`in`.read() == -1) "1 0" else "0 1")
            // 인자 파일의 프로퍼티를 받았는지, 같은 프로퍼티는 그 뒤에 준 값이 이겼는지 알려 줌.
            "argfile" -> {
                val fromFile = System.getProperty("from.argfile") == "yes"
                result.writeText(if (fromFile && System.getProperty("order") == "after") "1 0" else "0 1")
            }
            else -> result.writeText("2 0")
        }
    }
}

/** [FakeTestRun]이 띄우는 하위 프로세스. 누가 끝낼 때까지 기다림. */
object FakeHelper {
    @JvmStatic
    fun main(args: Array<String>) = Thread.sleep(Long.MAX_VALUE)
}

/** [ForkedTestsTest]가 띄웠다가 강제로 끝내는 러너. 테스트 JVM을 띄우고 그 실행이 끝나기를 기다림. */
object FakeRunner {
    @JvmStatic
    fun main(args: Array<String>) {
        forkedTests(File(args[0])).run("6", null)
    }
}

private fun forkedTests(workDir: File, maxParallelForks: Int = 1, jvmArgs: List<String> = emptyList()) = ForkedTests(
    java = File(ProcessHandle.current().info().command().get()),
    jvmArgs = jvmArgs,
    classpath = System.getProperty("java.class.path").split(File.pathSeparator).map(::File),
    workDir = workDir,
    rootDir = workDir,
    maxParallelForks = maxParallelForks,
    mainClass = FakeTestRun::class.java.name,
)

/** [link]에 [target]을 가리키는 디렉터리 링크를 만듦. Windows는 관리자 권한 없이 되는 junction, 그 밖은 심볼릭 링크. */
fun createDirectoryLink(link: File, target: File): Boolean =
    if (System.getProperty("os.name").startsWith("Windows")) {
        ProcessBuilder("cmd", "/c", "mklink", "/J", link.path, target.path).redirectErrorStream(true).start().waitFor() == 0
    } else {
        runCatching { Files.createSymbolicLink(link.toPath(), target.toPath()) }.isSuccess
    }

class ForkedTestsTest {
    @Test
    fun `finished runs, timeouts and JVMs that exit without results are told apart`(@TempDir dir: File) {
        val tests = forkedTests(dir)

        assertEquals(RunResult.Finished(succeeded = 2, failed = 0), tests.run(NO_MUTANT, null))
        assertEquals(RunResult.Finished(succeeded = 1, failed = 1), tests.run("3", 30_000))
        assertEquals(RunResult.TimedOut, tests.run("1", 1_000))
        assertEquals(RunResult.Crashed(exitCode = 0), tests.run("2", 30_000))
        // 기준 실행의 출력만 남김.
        assertTrue(tests.baselineLog.exists())
    }

    @Test
    fun `huge methods are JIT-compiled unless the test task's JVM arguments say otherwise`(@TempDir dir: File) {
        // 변이를 넣은 메서드는 JIT 컴파일 한도(8000바이트)를 넘기 쉬움. 넘으면 인터프리터로만 돌아 아주 느려짐.
        assertEquals(RunResult.Finished(succeeded = 1, failed = 0), forkedTests(dir).run("jit", 30_000))

        val userSetting = forkedTests(File(dir, "user").apply { mkdirs() }, jvmArgs = listOf("-XX:+DontCompileHugeMethods"))
        assertEquals(RunResult.Finished(succeeded = 0, failed = 1), userSetting.run("jit", 30_000))
    }

    @Test
    fun `runs at the same time get their own worker number and temp directory`(@TempDir dir: File) {
        val tests = forkedTests(dir, maxParallelForks = 2)
        val threads = Executors.newFixedThreadPool(2)

        val results = try {
            List(2) { threads.submit(Callable { tests.run("4", 30_000) }) }.map { it.get() }
        } finally {
            threads.shutdown()
        }

        assertEquals(setOf(RunResult.Finished(1, 0), RunResult.Finished(2, 0)), results.toSet())
    }

    @Test
    fun `a link left in the temp directory does not lead to deleting what it points to`(@TempDir dir: File) {
        val keep = File(dir, "outside/keep.txt").apply { parentFile.mkdirs() }.apply { writeText("keep") }
        val work = File(dir, "work").apply { mkdirs() }
        val tests = forkedTests(work)

        // 첫 실행이 링크를 남기고, 실행이 끝날 때마다 임시 디렉터리가 지워짐.
        assertEquals(RunResult.Finished(succeeded = 1, failed = 0), tests.run("5", 30_000))
        assertEquals(RunResult.Finished(succeeded = 2, failed = 0), tests.run(NO_MUTANT, null))

        assertTrue(keep.exists(), "the file the link points to was deleted")
        assertEquals(emptyList<String>(), work.list()!!.filter { it.startsWith("run-") }, "run directories or the link were left behind")
    }

    @Test
    fun `a runner killed midway leaves nothing for the next runner's tests to see`(@TempDir dir: File) {
        val work = File(dir, "work").apply { mkdirs() }
        val runner = ProcessBuilder(
            ProcessHandle.current().info().command().get(), "-cp", System.getProperty("java.class.path"),
            FakeRunner::class.java.name, work.path,
        ).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        val marker = try {
            waitForMarker(work)
        } finally {
            runner.destroyForcibly().waitFor()
        }

        // 표식을 열어 둔 채로 돌림. Windows에서는 열린 파일을 지울 수 없어, 앞 실행의 파일을 못 지우는 경우까지 봄.
        FileInputStream(marker).use {
            assertEquals(RunResult.Finished(succeeded = 1, failed = 0), forkedTests(work).run("7", 30_000))
        }
    }

    @Test
    fun `a helper process of a timed out run does not outlive it`(@TempDir dir: File) {
        assertEquals(RunResult.TimedOut, forkedTests(dir).run("8", 5_000))

        val helper = ProcessHandle.of(File(dir, "helper.pid").readText().toLong())
        val alive = helper.map { it.isAlive }.orElse(false)
        helper.ifPresent { it.destroyForcibly() }
        assertFalse(alive, "the helper process is still running")
    }

    @Test
    fun `a run reading stdin gets end of input at once, as under the test task`(@TempDir dir: File) {
        assertEquals(RunResult.Finished(succeeded = 1, failed = 0), forkedTests(dir).run("9", 30_000))
    }

    @Test
    fun `an argument file among the JVM arguments is read in its place, as under the test task`(@TempDir dir: File) {
        val userArgs = File(dir, "user.args").apply { writeText("-Dfrom.argfile=yes\n-Dorder=file\n") }
        val tests = forkedTests(dir, jvmArgs = listOf("@$userArgs", "-Dorder=after"))

        assertEquals(RunResult.Finished(succeeded = 1, failed = 0), tests.run("argfile", 30_000))
    }

    @Test
    fun `a work directory past the Windows path limit still starts the test JVM`(@TempDir dir: File) {
        val deep = File(dir, List(3) { "d".repeat(100) }.joinToString(File.separator)).apply { mkdirs() }

        assertEquals(RunResult.Finished(succeeded = 2, failed = 0), forkedTests(deep).run(NO_MUTANT, null))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a long path on a network share is passed in the network form without the length limit`() {
        val rest = """server\share\""" + "d".repeat(300) + """\java-0.args"""

        assertEquals("""\\?\UNC\$rest""", launcherPath(File("""\\$rest""")))
    }

    private fun waitForMarker(work: File): File {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (System.nanoTime() < deadline) {
            work.walkTopDown().firstOrNull { it.name == "marker" }?.let { return it }
            Thread.sleep(50)
        }
        error("the test JVM did not leave its marker")
    }
}
