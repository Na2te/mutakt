package dev.mutakt.runner

import dev.mutakt.jvm.CRASH_LOG_LIMIT
import dev.mutakt.runtime.MutantSwitch.MUTANT_PROPERTY
import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import dev.mutakt.testing.createDirectoryLink
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.abort
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.io.FileInputStream
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.DosFileAttributes
import java.nio.file.attribute.UserDefinedFileAttributeView
import java.util.Collections
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/** [ForkedTestsTest]가 띄우는 가짜 테스트 JVM. 켜진 변이체 번호에 따라 정해진 대로 끝남. */
object FakeTestRun {
    @JvmStatic
    fun main(args: Array<String>) {
        val result = File(args.toList().chunked(2).associate { (name, value) -> name to value }.getValue("--result"))
        val mutant = System.getProperty(MUTANT_PROPERTY)
        if (mutant == NO_MUTANT && java.lang.Boolean.getBoolean("mutakt.test.failBaseline")) {
            return writeTestResult(result, 0, 1, listOf("baseline failure"))
        }
        if (mutant.startsWith("capped-crash-") && !File(result.parentFile.parentFile, "finish").isFile) {
            println("x".repeat(100_000) + mutant)
            exitProcess(19)
        }
        when (System.getProperty(MUTANT_PROPERTY)) {
            "heap-exhaustion" -> println(ByteArray(64 * 1024 * 1024).size)
            "noisy-crash" -> {
                print("x".repeat(100_000))
                println("diagnostic tail retained")
                exitProcess(19)
            }
            ":example#1", ":example#2", ":example#10" -> {
                println(if (mutant == ":example#10") "message" else "0message")
                exitProcess(19)
            }
            "1" -> Thread.sleep(Long.MAX_VALUE)
            // 결과를 쓰고 나서 끝나지 않음. 바쁜 PC에서 종료가 늦어지는 것을 흉내 냄.
            "result-then-hang" -> {
                val part = File(result.path + ".part")
                part.writeText("1 0")
                Files.move(part.toPath(), result.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                Thread.sleep(Long.MAX_VALUE)
            }
            // 클래스패스 기록까지 남기고 끝나지 않음. 테스트가 시작된 뒤의 시간 초과를 흉내 냄.
            "record-then-hang" -> {
                File(result.parentFile, CLASSPATH_CHECK).writeText("ok")
                Thread.sleep(Long.MAX_VALUE)
            }
            "2" -> exitProcess(0)
            "unknown-gradle-stop" -> {
                File(result.parentFile, CLASSPATH_CHECK).writeText("ok")
                File(result.parentFile, GRADLE_STOP).writeText("task-timeout-unknown\t5000")
                println("nested build failed")
                exitProcess(19)
            }
            // 별도 빌드가 태스크 시간 제한으로 스스로 멈춤: 클래스패스 기록과 멈춤 기록을 남기고 결과 없이 끝남.
            "gradle-task-timeout", "gradle-task-timeout-malformed" -> {
                File(result.parentFile, CLASSPATH_CHECK).writeText("ok")
                val duration = if (mutant == "gradle-task-timeout") "5000" else "bad"
                File(result.parentFile, GRADLE_STOP).writeText("task-timeout\t$duration")
                exitProcess(1)
            }
            // 멈춤 기록을 남기고도 JVM이 늦게 끝남: 러너의 제한에 걸려 죽어도 시간 초과가 아니라 Gradle의 멈춤으로 읽어야 함.
            "gradle-stop-then-linger" -> {
                File(result.parentFile, CLASSPATH_CHECK).writeText("ok")
                File(result.parentFile, GRADLE_STOP).writeText("lock-timeout")
                Thread.sleep(Long.MAX_VALUE)
            }
            // 설정 단계의 잠금 대기: 클래스패스 기록 없이 멈춤 기록만 남김.
            "gradle-lock-timeout" -> {
                File(result.parentFile, GRADLE_STOP).writeText("lock-timeout")
                exitProcess(1)
            }
            "3" -> writeTestResult(result, 1, 1, listOf("failed"))
            "partial-failure" -> {
                File(result.parentFile, "assertions.tsv").writeText("unconfirmed\tAssertionError\tunknown\n")
                result.writeText("0 128 128 2059947\npartial")
                Thread.sleep(Long.MAX_VALUE)
            }
            "staged-only" -> File(result.path + ".part").writeText("1 0")
            // 결과를 다 쓴 뒤 옮기기 전에 러너의 제한(작업 디렉터리의 publish-late-start.txt에 적힌 시각 +
            // PUBLISH_LATE_LIMIT_MILLIS)이 지나고, 그 1초 뒤에야 옮김. 옮긴 뒤에도 끝나지 않음.
            "publish-late" -> {
                val part = File(result.path + ".part").apply { writeText("1 0") }
                val start = File(result.parentFile.parentFile, "publish-late-start.txt").readText().toLong()
                Thread.sleep(maxOf(0, start + PUBLISH_LATE_LIMIT_MILLIS + 1_000 - System.currentTimeMillis()))
                Files.move(part.toPath(), result.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                Thread.sleep(Long.MAX_VALUE)
            }
            // 결과를 다 쓰고 옮기지 못한 채 끝나지 않음.
            "staged-then-hang" -> {
                File(result.path + ".part").writeText("1 0")
                Thread.sleep(Long.MAX_VALUE)
            }
            // 별도 빌드가 `test` 태스크의 timeout을 지우지 못한 기록을 남기고 테스트를 마침.
            "timeout-not-cleared" -> {
                File(result.parentFile, TIMEOUT_NOT_CLEARED).writeText("The value for this property is final")
                File(result.parentFile, CLASSPATH_CHECK).writeText("ok")
                result.writeText("1 0")
            }
            // 작업 번호를 성공 수 자리에, 혼자 쓰는 빈 임시 디렉터리와 번호에 맞는 Gradle 프로퍼티를 받았는지를 실패 수
            // 자리에 적음. 동시에 도는 실행과 임시 디렉터리를 같이 쓰면 그 실행이 남긴 파일도 보임.
            "4" -> {
                val worker = System.getProperty("mutakt.worker")
                val runId = System.getProperty("mutakt.runId")
                check(UUID.fromString(runId).toString() == runId)
                check(System.getenv("MUTAKT_RUN_ID") == runId)
                val child = ProcessBuilder(
                    ProcessHandle.current().info().command().get(), "-cp", System.getProperty("java.class.path"),
                    FakeRunIdChild::class.java.name, runId,
                ).inheritIO().start()
                check(child.waitFor() == 0)
                File(result.parentFile.parentFile, "seen-run-$runId").writeText(worker)
                val tmpDir = File(System.getProperty("java.io.tmpdir"))
                val wasEmpty = tmpDir.list()!!.isEmpty()
                File(tmpDir, worker).writeText(worker)
                val gradleWorker = System.getProperty("org.gradle.test.worker") == worker
                Thread.sleep(500)
                val ownTmpDir = wasEmpty && tmpDir.list()!!.toList() == listOf(worker)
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
            "8", "halt-with-helper", "halt-detached", "timeout-detached" -> {
                val mutant = System.getProperty(MUTANT_PROPERTY)
                val ready = File(result.parentFile, "detached-ready")
                val helper = ProcessBuilder(
                    listOf(ProcessHandle.current().info().command().get(), "-cp", System.getProperty("java.class.path"),
                    FakeHelper::class.java.name) + if (mutant.endsWith("-detached")) listOf(ready.path) else emptyList(),
                ).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
                File(result.parentFile.parentFile, "helper.pid").writeText(processId(helper.toHandle()))
                if (mutant.endsWith("-detached")) while (!ready.exists()) Thread.sleep(5)
                if (mutant.startsWith("halt-")) Runtime.getRuntime().halt(23)
                Thread.sleep(Long.MAX_VALUE)
            }
            // `test` 태스크에서처럼 표준 입력의 `available()`이 0이고 읽으면 바로 입력 끝이 오는지 알려 줌.
            "9" -> result.writeText(if (System.`in`.available() == 0 && System.`in`.read() == -1) "1 0" else "0 1")
            // 인자 파일의 프로퍼티를 받았는지, 같은 프로퍼티는 그 뒤에 준 값이 이겼는지 알려 줌.
            "argfile" -> {
                val fromFile = System.getProperty("from.argfile") == "yes"
                result.writeText(if (fromFile && System.getProperty("order") == "after") "1 0" else "0 1")
            }
            // 받은 임시 디렉터리의 경로를 작업 디렉터리에 남김.
            "tmpdir" -> {
                File(result.parentFile.parentFile, "seen-tmpdir.txt").writeText(System.getProperty("java.io.tmpdir"))
                result.writeText("1 0")
            }
            // 임시 디렉터리에 읽기 전용 파일을 남김. Git이 객체 파일을 이렇게 만듦.
            "readonly" -> {
                File(System.getProperty("java.io.tmpdir"), "ro.txt").apply { writeText("x") }.setReadOnly()
                result.writeText("1 0")
            }
            "readonly-directory" -> {
                val tmp = File(System.getProperty("java.io.tmpdir"))
                File(tmp, "marker").writeText("left behind")
                tmp.setReadOnly()
                result.writeText("1 0")
            }
            // 임시 디렉터리에 바깥 파일(outside 프로퍼티)의 하드 링크를 남김. 로컬 git clone이 객체 파일을 이렇게 가져옴.
            // hardlink-new는 바깥 파일을 실행 중에 만들어 읽기 전용으로 둠. 임시 디렉터리보다 나중에 생긴 바깥 파일임.
            "hardlink", "hardlink-new" -> {
                val outside = File(System.getProperty("outside"))
                if (System.getProperty(MUTANT_PROPERTY) == "hardlink-new") outside.apply { writeText("keep") }.setReadOnly()
                val link = File(System.getProperty("java.io.tmpdir"), "link.txt")
                Files.createLink(link.toPath(), outside.toPath())
                result.writeText("1 0")
            }
            // Gradle 실행 방식의 Test 태스크가 복사본이 아닌 클래스패스로 돈 것처럼 적음.
            "classpath-defeated" -> {
                File(result.parentFile, CLASSPATH_CHECK).writeText("classpath [live/build/classes]")
                result.writeText("1 0")
            }
            // 테스트를 돌렸다고 결과를 남기지만 클래스패스 기록은 남기지 않음.
            "classpath-absent" -> result.writeText("1 0")
            "no-tests" -> result.writeText(NO_TEST_CLASSES_RESULT)
            "task-skipped" -> result.writeText(TEST_TASK_SKIPPED_RESULT)
            "classpath-kept" -> {
                File(result.parentFile, CLASSPATH_CHECK).writeText("ok")
                result.writeText("1 0")
            }
            "emit-class" -> {
                val target = Path.of(System.getProperty("fixture.class.output"))
                FakeRunIdChild::class.java.getResourceAsStream("FakeRunIdChild.class")!!.use { Files.copy(it, target) }
                result.writeText("1 0")
            }
            else -> result.writeText("2 0")
        }
    }
}

/** `publish-late` 실행에 주는 러너의 제한(밀리초). JVM이 떠서 결과를 다 쓸 만큼 넉넉함. */
private const val PUBLISH_LATE_LIMIT_MILLIS = 10_000L

/** A child process receives the run namespace through its environment. */
object FakeRunIdChild {
    @JvmStatic
    fun main(args: Array<String>) {
        check(System.getenv("MUTAKT_RUN_ID") == args.single())
    }
}

/** [FakeTestRun]이 띄우는 하위 프로세스. 누가 끝낼 때까지 기다림. */
object FakeHelper {
    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isNotEmpty()) {
            check(PosixProcesses.instance.setsid() > 0)
            File(args[0]).writeText("ready")
        }
        Thread.sleep(Long.MAX_VALUE)
    }
}

/** [ForkedTestsTest]가 띄웠다가 강제로 끝내는 러너. 테스트 JVM을 띄우고 그 실행이 끝나기를 기다림. */
object FakeRunner {
    @JvmStatic
    fun main(args: Array<String>) {
        forkedTests(File(args[0]), jvmArgs = listOf("-Djava.io.tmpdir=${args[1]}")).run("6", null)
    }
}

/** 임시 디렉터리 하나를 만들어 기록하고 그 경로를 찍은 뒤 지우지 않고 끝나는 러너. 끝난 러너가 남긴 것을 흉내 냄. */
object FakeAbandoningRunner {
    @JvmStatic
    fun main(args: Array<String>) = print(RunTempDirectories(Path.of(args[0])).create())
}

/** [ForkedTestsTest]가 작업 디렉터리를 정해 띄우는 러너. 변이체 하나를 돌리고 그 결과를 찍음. */
object FakeMutantRunner {
    @JvmStatic
    fun main(args: Array<String>) = print(forkedTests(File(args[0])).run("3", 30_000))
}

private fun forkedTests(
    workDir: File,
    maxParallelForks: Int = 1,
    jvmArgs: List<String> = emptyList(),
    cleanupWaitMillis: Long = 1_000,
    warn: (String) -> Unit = System.err::println,
) = ForkedTests(
    java = File(ProcessHandle.current().info().command().get()),
    jvmArgs = jvmArgs,
    classpath = System.getProperty("java.class.path").split(File.pathSeparator).map(::File),
    workDir = workDir,
    rootDir = workDir,
    maxParallelForks = maxParallelForks,
    mainClass = FakeTestRun::class.java.name,
    cleanupWaitMillis = cleanupWaitMillis,
    warn = warn,
)

class ForkedTestsTest {
    @Test
    fun `parallel crashes share a bounded local budget and newer attempts retire stale tails`(@TempDir dir: File) {
        val warnings = Collections.synchronizedList(mutableListOf<String>())
        val tests = forkedTests(dir, maxParallelForks = 2, warn = { warnings.add(it) })
        val ids = (0 until CRASH_LOG_LIMIT + 3).map { "capped-crash-$it" }
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        fun crash(batch: List<String>) {
            batch.map { id -> pool.submit<RunResult> { tests.run(id, 30_000) } }.forEach {
                assertEquals(RunResult.Crashed(19), it.get())
            }
        }
        try {
            crash(ids.take(CRASH_LOG_LIMIT))
            assertTrue(warnings.none { "further crash output is omitted" in it })
            crash(listOf(ids[CRASH_LOG_LIMIT]))
            assertEquals(1, warnings.count { "further crash output is omitted" in it })
            crash(ids.drop(CRASH_LOG_LIMIT + 1))
        } finally { pool.shutdownNow() }
        assertEquals(1, warnings.count { "further crash output is omitted" in it })
        val folder = File(dir, "crashes")
        val tails = folder.listFiles().orEmpty()
        assertEquals(CRASH_LOG_LIMIT, tails.size)
        assertEquals(1_048_576L, tails.sumOf { it.length() })
        val id = ids.first { tests.testsRunningWhenInterrupted(it).isNotEmpty() }
        val referenced = tails.single { file -> tests.testsRunningWhenInterrupted(id).any { file.absolutePath in it } }
        assertTrue(referenced.readText().trimEnd().endsWith(id))
        File(dir, "finish").createNewFile()
        assertEquals(RunResult.Finished(2, 0), tests.run(id, 30_000))
        assertFalse(referenced.exists())
        assertTrue(tests.testsRunningWhenInterrupted(id).isEmpty())
        val keep = File(folder, "my.log").apply { writeText("keep") }
        forkedTests(dir)
        assertEquals(listOf(keep), folder.listFiles().orEmpty().toList())
    }

    @Test
    fun `each crashed mutant retains its own output when IDs or output share a prefix`(@TempDir dir: File) {
        val tests = forkedTests(dir)
        val expected = mapOf(":example#1" to "0message", ":example#2" to "0message", ":example#10" to "message")
        for (id in expected.keys) assertEquals(RunResult.Crashed(19), tests.run(id, 30_000), id)

        val logs = File(dir, "crashes").listFiles().orEmpty()
        assertEquals(expected.size, logs.size)
        for ((id, output) in expected) {
            val reference = tests.testsRunningWhenInterrupted(id).single()
            val log = logs.single { reference.endsWith(it.absolutePath) }
            assertEquals(output, log.readLines().lastOrNull(), "last crash output for $id")
        }
    }

    @Test
    fun `a regular file at the crash directory is preserved and a later crash can be logged`(@TempDir dir: File) {
        val warnings = mutableListOf<String>()
        val tests = forkedTests(dir, warn = warnings::add)
        val occupied = File(dir, "crashes").apply { writeText("keep") }
        val id = ":example#1"
        assertEquals(RunResult.Crashed(19), tests.run(id, 30_000))
        assertEquals("keep", occupied.readText())
        assertTrue(tests.testsRunningWhenInterrupted(id).isEmpty())
        assertTrue(warnings.single().contains("not a local directory"))

        Files.delete(occupied.toPath())
        assertEquals(RunResult.Crashed(19), tests.run(id, 30_000))
        val log = occupied.listFiles().orEmpty().single()
        assertTrue(tests.testsRunningWhenInterrupted(id).single().endsWith(log.absolutePath))
        assertEquals("0message", log.readLines().last())
    }

    @Test
    fun `an existing crash log cannot be overwritten or reported as evidence for another run`(@TempDir dir: File) {
        val id = ":example#1"
        assertEquals(RunResult.Crashed(19), forkedTests(dir).run(id, 30_000))
        val log = File(dir, "crashes").listFiles().orEmpty().single()
        val warnings = mutableListOf<String>()
        val next = forkedTests(dir, warn = warnings::add)
        // Restore an old report after initialization, occupying the name this crash would use.
        log.parentFile.mkdirs()
        log.writeText("restored evidence")
        assertEquals(RunResult.Crashed(19), next.run(id, 30_000))
        assertEquals("restored evidence", log.readText())
        assertTrue(warnings.single().contains("could not retain crash output for $id"))
        assertTrue(next.testsRunningWhenInterrupted(id).isEmpty())
    }

    @ParameterizedTest
    @ValueSource(strings = ["startup", "heap"])
    fun `JVM startup and heap failures preserve their diagnostic evidence`(kind: String, @TempDir dir: File) {
        val args = if (kind == "startup") listOf("-XX:MutaktInvalidOption") else listOf("-Xmx16m")
        val tests = forkedTests(dir, jvmArgs = args)
        val result = tests.run("heap-exhaustion", 30_000)
        assertTrue(result is RunResult.Crashed, result.toString())
        val log = File(dir, "crashes").listFiles()!!.single().readText()
        assertTrue((if (kind == "startup") "MutaktInvalidOption" else "OutOfMemoryError") in log, log)
    }

    @Test
    fun `crash diagnostics retain a bounded tail without blocking a noisy JVM`(@TempDir dir: File) {
        val tests = forkedTests(dir)
        assertEquals(RunResult.Crashed(19), tests.run("noisy-crash", 30_000))
        val log = File(dir, "crashes").listFiles()!!.single()
        assertEquals(65_536L, log.length())
        assertTrue(log.readText().contains("diagnostic tail retained"))
        assertTrue(tests.testsRunningWhenInterrupted("noisy-crash").any { log.absolutePath in it })
    }

    @Test
    fun `a failed baseline and a passing mutant do not create an assertion log`(@TempDir dir: File) {
        val tests = forkedTests(dir, jvmArgs = listOf("-Dmutakt.test.failBaseline=true"))
        val log = File(dir, "failures.tsv")
        assertEquals(RunResult.Finished(0, 1, listOf("baseline failure")), tests.run(NO_MUTANT, null))
        tests.writeFailureLog(log)
        assertFalse(log.exists())

        assertEquals(RunResult.Finished(2, 0), tests.run("passing", 30_000))
        tests.writeFailureLog(log)
        assertFalse(log.exists())
    }

    @Test
    fun `finished runs, timeouts and JVMs that exit without results are told apart`(@TempDir dir: File) {
        val tests = forkedTests(dir)

        assertEquals(RunResult.Finished(succeeded = 2, failed = 0), tests.run(NO_MUTANT, null))
        assertEquals(RunResult.Finished(1, 1, listOf("failed")), tests.run("3", 30_000))
        assertEquals(RunResult.TimedOut, tests.run("1", 1_000))
        assertEquals(RunResult.Crashed(exitCode = 0), tests.run("2", 30_000))
        // 기준 실행의 출력만 남김.
        assertTrue(tests.baselineLog.exists())
    }

    @Test
    fun `the test JVM's default charset is the file encoding the test task gives it`(@TempDir dir: File) {
        val tests = forkedTests(dir, jvmArgs = listOf("-Dfile.encoding=x-windows-949"))
        assertEquals(Charset.forName("x-windows-949"), tests.testCharset)
        // 이 JDK에 없는 이름이면 테스트 JVM처럼 UTF-8로 봄. 러너가 멈추지 않음.
        assertEquals(Charsets.UTF_8, forkedTests(dir, jvmArgs = listOf("-Dfile.encoding=no-such-charset")).testCharset)
    }

    @Test
    fun `runs at the same time get their own worker number and temp directory`(@TempDir dir: File) {
        val tests = forkedTests(dir, maxParallelForks = 2, jvmArgs = listOf("-Dmutakt.runId=inherited"))
        val threads = Executors.newFixedThreadPool(2)

        val results = try {
            List(2) { threads.submit(Callable { tests.run("4", 30_000) }) }.map { it.get() }
        } finally {
            threads.shutdown()
        }

        assertEquals(setOf(RunResult.Finished(1, 0), RunResult.Finished(2, 0)), results.toSet())
        assertEquals(2, dir.listFiles()!!.count { it.name.startsWith("seen-run-") })
        val repeated = tests.run("4", 30_000)
        assertTrue(repeated in setOf(RunResult.Finished(1, 0), RunResult.Finished(2, 0)))
        val namespaces = dir.listFiles()!!.filter { it.name.startsWith("seen-run-") }
        assertEquals(3, namespaces.size, "a repeated worker must receive a fresh run namespace")
        assertEquals(setOf("1", "2"), namespaces.map { it.readText() }.toSet())
    }

    @Test
    fun `a link left in the temp directory does not lead to deleting what it points to`(@TempDir dir: File) {
        val keep = File(dir, "outside/keep.txt").apply { parentFile.mkdirs() }.apply { writeText("keep") }
        val work = File(dir, "work").apply { mkdirs() }
        val tmp = File(dir, "tmp")
        val tests = forkedTests(work, jvmArgs = listOf("-Djava.io.tmpdir=$tmp"))

        // 첫 실행이 링크를 남기고, 실행이 끝날 때마다 임시 디렉터리가 지워짐.
        assertEquals(RunResult.Finished(succeeded = 1, failed = 0), tests.run("5", 30_000))
        assertEquals(RunResult.Finished(succeeded = 2, failed = 0), tests.run(NO_MUTANT, null))

        assertTrue(keep.exists(), "the file the link points to was deleted")
        assertEquals(emptyList<String>(), work.list()!!.filter { it.startsWith("run-") }, "run directories were left behind")
        assertEquals(emptyList<String>(), leftovers(tmp), "temp directories or the link were left behind")
    }

    @Test
    fun `a run's temp directory has a short name in the test task's temp directory`(@TempDir dir: File) {
        val systemTmp = runTmpDir(dir)
        assertEquals(File(System.getProperty("java.io.tmpdir")), systemTmp.parentFile)
        // 이름이 길면 테스트가 그 안에 만드는 유닉스 도메인 소켓의 경로가 한도(100자 남짓)를 넘음. 길이는 실행마다 같고,
        // 숫자로 시작해 Windows가 장치에 쓰는 이름(com1 등)이 되지 않음.
        assertTrue(systemTmp.name.matches(Regex("[1-9][0-9a-z]{3}")), "unexpected temp directory name ${systemTmp.name}")

        // test 태스크가 정한 임시 디렉터리는 없으면 만들어서 씀.
        val userTmp = File(dir, "user tmp")
        assertEquals(userTmp, runTmpDir(dir, "-Djava.io.tmpdir=$userTmp").parentFile)
    }

    @Test
    fun `a temp directory given inside a JVM argument file is the parent of run temp directories`(@TempDir dir: File) {
        // `jvmArgs("@jvm.args")`의 파일 안에 둔 값도 `test` 태스크의 JVM이 받는 값임. 같은 프로퍼티는 펼친 순서의 마지막
        // 값이 이김.
        val inFile = File(dir, "in file")
        val argFile = File(dir, "jvm.args").apply { writeText("-Dother=x\n\"-Djava.io.tmpdir=${inFile.path.replace("\\", "\\\\")}\"\n") }
        assertEquals(inFile, runTmpDir(dir, "@${argFile.path}").parentFile)
        assertEquals(inFile, runTmpDir(dir, "-Djava.io.tmpdir=${File(dir, "before")}", "@${argFile.path}").parentFile)
        val after = File(dir, "after")
        assertEquals(after, runTmpDir(dir, "@${argFile.path}", "-Djava.io.tmpdir=$after").parentFile)
    }

    @Test
    fun `argument file comments and quotes agree with the actual Java launcher`(@TempDir dir: File) {
        File(dir, "ArgProbe.java").writeText("""
            import java.util.Base64;
            import java.nio.charset.StandardCharsets;
            class ArgProbe {
                static void printValue(String value) {
                    System.out.println(Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)));
                }
                public static void main(String[] args) {
                    printValue("-Dmutakt.probe=" + System.getProperty("mutakt.probe"));
                    for (String arg : args) printValue(arg);
                }
            }
        """.trimIndent())
        val content = buildString {
            // Split the first quoted escape across two 4096-byte reads by the launcher.
            val property = "\"-Dmutakt.probe=first"
            append(" ".repeat(4095 - property.length))
            append(property)
            append("\\nsecond\\rthird\\tfourth\\flast\"\n")
            append("ArgProbe.java\n-Djava.io.tmpdir=scratch#cache\r\n")
            append("\"-Dquoted=scratch#cache\" standalone # comment\n")
            append("prefix'KEPT'unquoted#comment\nNEXT\n\"\" next\n")
            append(" ".repeat(8192 - 4 - length))
            append("longToken#comment across the read boundary\nnextToken\n")
            append("\"a\\\n   b\" trailing#comment")
        }
        val file = File(dir, "probe.args").apply { writeText(content, nativeCharset) }
        val process = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path, "@${file.name}")
            .directory(dir).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readLines()
        assertEquals(0, process.waitFor(), output.toString())
        val actual = output.map { String(java.util.Base64.getDecoder().decode(it), Charsets.UTF_8) }
        assertEquals("-Dmutakt.probe=first\nsecond\rthird\tfourth\u000clast", actual.first())
        val expected = listOf(actual.first(), "ArgProbe.java") + actual.drop(1)
        assertEquals(expected, expandJavaArgumentFiles(listOf("@${file.name}"), dir))
    }

    @Test
    fun `argument files expand in order the way java reads them`(@TempDir dir: File) {
        val file = File(dir, "a.args").apply { writeText("-Da=1 # comment\n'-Db=two words'\n@nested") }
        assertEquals(
            listOf("-Dz=0", "-Da=1", "-Db=two words", "@nested", "@literal", "@", "--disable-@files", "@${file.path}"),
            expandJavaArgumentFiles(
                listOf("-Dz=0", "@${file.name}", "@@literal", "@", "--disable-@files", "@${file.path}"), dir,
            ),
        )
        assertEquals(listOf("-Dz=0"), expandJavaArgumentFiles(listOf("-Dz=0", "@missing.args"), dir))
    }

    @Test
    fun `argument file expansion preserves the last word at end of file`(@TempDir dir: File) {
        val file = File(dir, "jvm.args")
        fun expand(text: String): List<String> {
            file.writeText(text, nativeCharset)
            return expandJavaArgumentFiles(listOf("@${file.name}"), dir)
        }

        assertEquals(listOf("-Dprobe=open value"), expand("\"-Dprobe=open value"))
        assertEquals(0, expand("\"\"").size)
        assertEquals(listOf(""), expand("\"\" "))
        assertEquals(emptyList<String>(), expand("first\"quoted\"tail#comment"))
        assertEquals(emptyList<String>(), expand("\"unfinished\\"))
    }

    @Test
    fun `the temp directory property ends with a separator for code that appends a filename`(@TempDir dir: File) {
        runTmpDir(dir)
        val path = File(dir, "seen-tmpdir.txt").readText()
        assertTrue(path.endsWith(File.separator), "java.io.tmpdir must end with a separator: $path")
        assertEquals(File(path), File(path + "marker").parentFile)
    }

    @Test
    fun `a temp directory path the code page cannot write is replaced by the work directory`(@TempDir dir: File) {
        // 테스트 JVM의 명령줄을 거치며 OS 기본 문자셋에 없는 글자가 `?`가 되는 경로. é는 한국어 Windows(MS949)에,
        // 한은 영어 Windows(windows-1252)에 없음. 둘 다 쓸 수 있는 UTF-8 등에서는 건너뜀.
        val letter = listOf("é", "한").firstOrNull { !nativeCharset.newEncoder().canEncode(it) }
            ?: abort("$nativeCharset can write all the candidate letters")
        assertEquals(dir, runTmpDir(dir, "-Djava.io.tmpdir=${File(dir, "tmp-$letter")}").parentFile)
    }

    @Test
    fun `a read-only file left in the temp directory is deleted with it`(@TempDir dir: File) {
        val work = File(dir, "work").apply { mkdirs() }
        val tmp = File(dir, "tmp")
        val tests = forkedTests(work, jvmArgs = listOf("-Djava.io.tmpdir=$tmp"))

        assertEquals(RunResult.Finished(succeeded = 1, failed = 0), tests.run("readonly", 30_000))

        assertEquals(emptyList<String>(), leftovers(tmp), "the temp directory was left behind")
        assertEquals(emptyList<String>(), work.list()!!.filter { it.startsWith("run-") }, "the run directory was left behind")
    }

    @Test
    fun `a run making its temp directory read-only leaves no files behind`(@TempDir dir: File) {
        val work = File(dir, "work").apply { mkdirs() }
        val tmp = File(dir, "tmp")
        val tests = forkedTests(work, jvmArgs = listOf("-Djava.io.tmpdir=$tmp"))

        try {
            assertEquals(RunResult.Finished(1, 0), tests.run("readonly-directory", 30_000))
            assertEquals(emptyList<String>(), leftovers(tmp), "the temp directory was left behind")
            assertEquals(emptyList<String>(), work.list()!!.filter { it.startsWith("run-") })
        } finally {
            // 수정 전 실패를 재현해도 @TempDir가 그 뒤에 정리할 수 있게 함.
            tmp.listFiles().orEmpty().forEach { it.setWritable(true) }
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a file outside that a run hard-links into its temp directory stays read-only`(@TempDir dir: File) {
        // 실행 전부터 있던 바깥 파일. 속성은 이름이 아니라 파일에 붙어서, 링크 쪽에서 풀면 이 파일도 쓸 수 있게 됨.
        // 다른 OS는 읽기 전용 파일도 지워져, 러너가 속성을 푸는 것은 Windows뿐임.
        val outside = File(dir, "outside.txt").apply { writeText("keep") }.apply { setReadOnly() }
        val work = File(dir, "work").apply { mkdirs() }
        val tests = forkedTests(work, jvmArgs = listOf("-Djava.io.tmpdir=${File(dir, "tmp")}", "-Doutside=$outside"))

        assertEquals(RunResult.Finished(succeeded = 1, failed = 0), tests.run("hardlink", 30_000))

        // 바깥 원본은 지우기가 되든 거부되든 그대로여야 함.
        val attributes = Files.readAttributes(outside.toPath(), DosFileAttributes::class.java)
        assertTrue(attributes.isReadOnly, "the file the link points to lost its read-only attribute")
        assertEquals("keep", outside.readText())
        // Windows 10 1809 전이나 POSIX 지우기가 없는 파일 시스템은 읽기 전용 링크가 든 폴더를 지우지 못하고 남김.
        if (supportsReadOnlyDelete(dir)) {
            assertEquals(emptyList<String>(), leftovers(File(dir, "tmp")), "the read-only link kept the temp directory")
            assertEquals(emptyList<String>(), work.list()!!.filter { it.startsWith("run-") })
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a read-only file a run creates outside and hard-links in stays read-only`(@TempDir dir: File) {
        // 임시 디렉터리보다 나중에 생긴 바깥 파일. 만든 시각으로는 임시 디렉터리 안의 파일과 가려낼 수 없음.
        val outside = File(dir, "outside.txt")
        val work = File(dir, "work").apply { mkdirs() }
        val tests = forkedTests(work, jvmArgs = listOf("-Djava.io.tmpdir=${File(dir, "tmp")}", "-Doutside=$outside"))

        assertEquals(RunResult.Finished(succeeded = 1, failed = 0), tests.run("hardlink-new", 30_000))

        val attributes = Files.readAttributes(outside.toPath(), DosFileAttributes::class.java)
        assertTrue(attributes.isReadOnly, "the file the link points to lost its read-only attribute")
        assertEquals("keep", outside.readText())
        if (supportsReadOnlyDelete(dir)) {
            assertEquals(emptyList<String>(), leftovers(File(dir, "tmp")), "the read-only link kept the temp directory")
        }
    }

    @Test
    fun `a runner killed midway leaves nothing for the next runner's tests to see`(@TempDir dir: File) {
        val work = File(dir, "work").apply { mkdirs() }
        val tmp = File(dir, "tmp")
        val marker = killRunnerMidway(work, tmp)

        // 표식을 열어 둔 채로 돌림. Windows에서는 열린 파일을 지울 수 없어, 앞 실행의 파일을 못 지우는 경우까지 봄.
        FileInputStream(marker).use {
            val tests = forkedTests(work, jvmArgs = listOf("-Djava.io.tmpdir=$tmp"))
            assertEquals(RunResult.Finished(succeeded = 1, failed = 0), tests.run("7", 30_000))
        }
    }

    @Test
    fun `what a killed runner left behind is deleted when the next runner starts`(@TempDir dir: File) {
        val work = File(dir, "work").apply { mkdirs() }
        val tmp = File(dir, "tmp")
        val marker = killRunnerMidway(work, tmp)

        // Windows에서는 열린 파일을 지울 수 없음. 그때 지우지 못한 것은 그다음 러너가 시작할 때 다시 지움.
        FileInputStream(marker).use { forkedTests(work, jvmArgs = listOf("-Djava.io.tmpdir=$tmp")) }
        forkedTests(work, jvmArgs = listOf("-Djava.io.tmpdir=$tmp"))

        assertEquals(emptyList<String>(), work.list()!!.filter { it.startsWith("run-") }, "run directories were left behind")
        assertEquals(emptyList<String>(), leftovers(tmp), "temp directories were left behind")
    }

    @Test
    fun `a helper process of a timed out run does not outlive it`(@TempDir dir: File) {
        assertEquals(RunResult.TimedOut, forkedTests(dir).run("8", 30_000))

        val helper = helperProcess(File(dir, "helper.pid").readText())
        val alive = helper.map { it.isAlive }.orElse(false)
        certainHelper(File(dir, "helper.pid").readText()).ifPresent { it.destroyForcibly() }
        assertFalse(alive, "the helper process is still running")
    }

    @Test
    fun `halting immediately after starting a helper does not leave it running`(@TempDir dir: File) {
        try {
            assertEquals(RunResult.Crashed(23), forkedTests(dir).run("halt-with-helper", 30_000))
            val helper = helperProcess(File(dir, "helper.pid").readText())
            assertFalse(helper.map { it.isAlive }.orElse(false), "Runtime.halt orphaned the helper")
        } finally {
            File(dir, "helper.pid").takeIf { it.exists() }?.readText()?.let { id ->
                certainHelper(id).ifPresent { destroyAll(listOf(it)) }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["halt-detached", "timeout-detached"])
    @EnabledOnOs(OS.LINUX)
    fun `detached helpers are reaped after a halt or timeout`(mutant: String, @TempDir dir: File) {
        try {
            val expected = if (mutant.startsWith("halt-")) RunResult.Crashed(23) else RunResult.TimedOut
            assertEquals(expected, forkedTests(dir).run(mutant, 30_000))
            val helper = helperProcess(File(dir, "helper.pid").readText())
            assertFalse(helper.map { it.isAlive }.orElse(false), "a detached helper survived cleanup")
        } finally {
            File(dir, "helper.pid").takeIf { it.exists() }?.readText()?.let { id ->
                certainHelper(id).ifPresent { destroyAll(listOf(it)) }
            }
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `cleanup waits briefly for a file handle left by an exiting JVM`(@TempDir dir: File) {
        val work = File(dir, "work").apply { mkdirs() }
        val oldRun = File(work, "run-old").apply { mkdirs() }
        File(oldRun, "command.bin").writeText("left behind")
        val tmp = File(dir, "tmp").apply { mkdirs() }
        val abandoned = abandonTempDirectory(tmp)
        val locked = File(abandoned, "bootstrap.jar").apply { writeText("still open") }
        val input = FileInputStream(locked)
        val release = Thread { Thread.sleep(500); input.close() }.apply { start() }

        try {
            forkedTests(work, jvmArgs = listOf("-Djava.io.tmpdir=$tmp"), cleanupWaitMillis = 120_000)
            assertFalse(abandoned.exists(), "cleanup returned before the exiting JVM released its file")
            assertFalse(oldRun.exists())
            assertEquals(emptyList<String>(), leftovers(tmp))
        } finally {
            input.close()
            release.join()
        }
    }

    @Test
    fun `what a killed runner left behind is deleted even after clean removed the work directory`(@TempDir dir: File) {
        val work = File(dir, "work").apply { mkdirs() }
        val tmp = File(dir, "tmp")
        killRunnerMidway(work, tmp)
        // `clean`은 build/tmp/mutate를 지움. 실행 디렉터리가 사라져도 임시 디렉터리의 기록은 그 옆에 남음.
        // 강제로 끝난 테스트 JVM이 파일을 놓을 때까지 지우기를 되풀이함.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (!work.deleteRecursively() && System.nanoTime() < deadline) Thread.sleep(50)
        assertFalse(work.exists(), "could not simulate clean")
        work.mkdirs()

        forkedTests(work, jvmArgs = listOf("-Djava.io.tmpdir=$tmp"))
        forkedTests(work, jvmArgs = listOf("-Djava.io.tmpdir=$tmp"))

        assertEquals(emptyList<String>(), leftovers(tmp), "the killed runner's temp directory was left behind")
    }

    @Test
    fun `a running runner's temp directory is not deleted by another runner`(@TempDir dir: File) {
        val tmp = File(dir, "tmp")
        val runner = startRunner(File(dir, "work").apply { mkdirs() }, tmp)
        try {
            val marker = waitForMarker(tmp)
            forkedTests(File(dir, "other").apply { mkdirs() }, jvmArgs = listOf("-Djava.io.tmpdir=$tmp"))
            assertTrue(marker.exists(), "another runner deleted the temp directory of a running one")
        } finally {
            runner.destroyForcibly().waitFor()
        }
    }

    @Test
    fun `a record does not lead to deleting what later took its directory's name`(@TempDir dir: File) {
        val tmp = File(dir, "tmp").apply { mkdirs() }
        val keep = File(dir, "outside/keep.txt").apply { parentFile.mkdirs() }.apply { writeText("keep") }
        val abandoned = abandonTempDirectory(tmp)
        // 기록한 디렉터리가 사라지고 같은 이름으로 바깥을 가리키는 링크가 생김.
        assertTrue(abandoned.delete())
        if (!createDirectoryLink(abandoned, keep.parentFile)) abort<Unit>("cannot create a directory link")

        forkedTests(File(dir, "work").apply { mkdirs() }, jvmArgs = listOf("-Djava.io.tmpdir=$tmp"))

        assertEquals("keep", keep.readText())
        assertTrue(File(abandoned, "keep.txt").exists(), "a link the record did not create was deleted")
        assertEquals(emptyList<String>(), records(tmp), "the stale record was kept")
    }

    @ParameterizedTest
    @ValueSource(strings = ["no token", "other token", "same directory without its token"])
    fun `a directory re-created under a recorded name is kept`(token: String, @TempDir dir: File) {
        val tmp = File(dir, "tmp").apply { mkdirs() }
        val abandoned = abandonTempDirectory(tmp)
        assertTrue(records(tmp).isNotEmpty(), "the abandoned directory was not recorded")
        if (token == "same directory without its token") {
            // 식별자(inode·파일 ID)가 그대로인 경우. 지운 inode를 다시 받은 디렉터리와 같음. 토큰이 없으면 확인되지 않음.
            Files.getFileAttributeView(abandoned.toPath(), UserDefinedFileAttributeView::class.java)
                .delete(RunTempDirectories.OWNER_ATTRIBUTE)
        } else {
            val created = Files.getAttribute(abandoned.toPath(), "basic:creationTime")
            assertTrue(abandoned.delete())
            // 같은 이름으로 다시 만든 디렉터리. NTFS 터널링처럼 옛 만든 시각을 이어받고, POSIX에서는 지운 inode를 다시 받을
            // 수 있음. 다른 실행의 토큰이 붙어 있어도 기록과 다르면 남의 것임.
            assertTrue(abandoned.mkdir())
            runCatching { Files.setAttribute(abandoned.toPath(), "basic:creationTime", created) }
            if (token == "other token") assertTrue(RunTempDirectories.writeToken(abandoned.toPath(), "f".repeat(32)))
        }
        val newer = File(abandoned, "new.txt").apply { writeText("new") }

        forkedTests(File(dir, "work").apply { mkdirs() }, jvmArgs = listOf("-Djava.io.tmpdir=$tmp"))

        assertEquals("new", newer.readText(), "a later directory of the same name was deleted")
        assertEquals(emptyList<String>(), records(tmp), "the stale record was kept")
    }

    @ParameterizedTest
    @ValueSource(strings = ["file", "link"])
    fun `a record folder that is not a private directory of this user is not used`(kind: String, @TempDir dir: File) {
        val tmp = File(dir, "tmp").apply { mkdirs() }
        val ledger = RunTempDirectories.ledgerFor(tmp.toPath())!!.toFile()
        val outside = File(dir, "outside").apply { mkdirs() }
        when (kind) {
            "file" -> ledger.writeText("not a directory")
            else -> if (!createDirectoryLink(ledger, outside)) abort<Unit>("cannot create a directory link")
        }
        val work = File(dir, "work").apply { mkdirs() }
        val tests = forkedTests(work, jvmArgs = listOf("-Djava.io.tmpdir=$tmp"))

        assertFalse(RunTempDirectories(tmp.toPath()).tracked, "a $kind was accepted as the record folder")
        assertEquals(RunResult.Finished(succeeded = 1, failed = 0), tests.run("tmpdir", 30_000))
        assertEquals(emptyList<String>(), outside.list()!!.toList(), "a record was written through the link")
        if (kind == "file") assertEquals("not a directory", ledger.readText())
        assertEquals(listOf(ledger.name), tmp.list()!!.toList(), "the run's temp directory was left behind")
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun `a record folder others can open is not used`(@TempDir dir: File) {
        val tmp = File(dir, "tmp").apply { mkdirs() }
        val ledger = RunTempDirectories.ledgerFor(tmp.toPath())!!
        Files.createDirectory(ledger)
        Files.setPosixFilePermissions(ledger, java.nio.file.attribute.PosixFilePermissions.fromString("rwxrwxrwx"))

        assertFalse(RunTempDirectories(tmp.toPath()).tracked)
    }

    @Test
    fun `a folder that cannot be recorded warns once and the run goes on`(@TempDir dir: File) {
        val tmp = dir.toPath()
        val warnings = mutableListOf<String>()
        val tmpDirs = RunTempDirectories(tmp, warn = warnings::add, warned = java.util.concurrent.atomic.AtomicBoolean(false))
        assertTrue(tmpDirs.tracked)
        // 기록 디렉터리는 쓸 수 있다고 확인한 뒤에 없애, 폴더마다 기록하는 데서만 실패하게 함.
        val ledger = RunTempDirectories.ledgerFor(tmp)!!
        Files.delete(ledger)

        val first = tmpDirs.create()
        val second = tmpDirs.create()

        assertTrue(Files.isDirectory(first) && Files.isDirectory(second), "the run did not get its temp folders")
        assertEquals(1, warnings.size, "expected one warning, got $warnings")
        assertTrue(warnings.single().contains(first.toString()), warnings.single())
    }

    @Test
    fun `a folder that is recorded does not warn`(@TempDir dir: File) {
        val warnings = mutableListOf<String>()
        val tmpDirs = RunTempDirectories(dir.toPath(), warn = warnings::add, warned = java.util.concurrent.atomic.AtomicBoolean(false))

        tmpDirs.create()

        assertEquals(emptyList<String>(), warnings)
    }

    @Test
    fun `a run folder from an older version keeps its record and the folder it names`(@TempDir dir: File) {
        val work = File(dir, "work").apply { mkdirs() }
        val named = File(dir, "named-by-old-record").apply { mkdirs() }
        val keep = File(named, "keep.txt").apply { writeText("keep") }
        val oldRun = File(work, "run-old").apply { mkdirs() }
        val record = File(oldRun, "tmpdir.txt").apply { writeText(named.absolutePath) }

        forkedTests(work, jvmArgs = listOf("-Djava.io.tmpdir=${File(dir, "tmp")}"))

        assertEquals("keep", keep.readText(), "the path in an unverifiable old record was followed")
        assertEquals(named.absolutePath, record.readText(), "the old record was erased")
    }

    @Test
    fun `a test task that did not run on the classpath copy stops the run instead of giving a verdict`(@TempDir dir: File) {
        val tests = forkedTests(dir)
        assertEquals(RunResult.Finished(succeeded = 1, failed = 0), tests.run("classpath-kept", 30_000))
        val failure = assertThrows(IllegalStateException::class.java) { tests.run("classpath-defeated", 30_000) }
        assertTrue("did not run on the classpath copy" in failure.message!! && "live/build/classes" in failure.message!!, failure.message)
    }

    @Test
    fun `a passing test JVM that changes the classpath invalidates its own result`(@TempDir dir: File) {
        val classes = File(dir, "classes")
        val output = File(classes, "dev/mutakt/runner/FakeRunIdChild.class")
        output.parentFile.mkdirs()
        val tests = ForkedTests(
            java = File(ProcessHandle.current().info().command().get()),
            classpath = System.getProperty("java.class.path").split(File.pathSeparator).map(::File) + classes,
            jvmArgs = listOf("-Dfixture.class.output=${output.absolutePath}"),
            mainClass = FakeTestRun::class.java.name, rootDir = dir, workDir = dir,
        )
        assertEquals(RunResult.Finished(succeeded = 1, failed = 0), tests.run("classpath-kept", 30_000))
        val failure = assertThrows(IllegalStateException::class.java) { tests.run("emit-class", 30_000) }
        assertTrue(output.isFile)
        assertTrue(output.path in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun `when the classpath record is required, a result without it is not accepted`(@TempDir dir: File) {
        val tests = ForkedTests(
            java = File(ProcessHandle.current().info().command().get()),
            classpath = System.getProperty("java.class.path").split(File.pathSeparator).map(::File),
            workDir = dir, rootDir = dir, mainClass = FakeTestRun::class.java.name, requireClasspathCheck = true,
        )
        assertEquals(RunResult.Finished(succeeded = 1, failed = 0), tests.run("classpath-kept", 30_000))
        // 아무 테스트도 돌지 않은 실행은 클래스를 읽지 않아 기록 없이 받음.
        assertEquals(RunResult.NoTestClasses, tests.run("no-tests", 30_000))
        // onlyIf가 거짓이라 건너뛴 실행도 클래스를 읽지 않아 기록 없이 받음.
        assertEquals(RunResult.TestTaskSkipped, tests.run("task-skipped", 30_000))
        // 테스트가 시작하기 전에 시간 초과로 끝난 실행은 클래스를 읽지 않아 판정 근거가 아님. 판정을 멈추지 않고 알림.
        assertEquals(RunResult.TimedOutBeforeTests, tests.run("1", 2_000))
        val absent = assertThrows(IllegalStateException::class.java) { tests.run("classpath-absent", 30_000) }
        assertTrue("without reporting that its tests ran on the classpath copy" in absent.message!!, absent.message)
        // 결과도 기록도 없이 끝난 실행은 별도 빌드가 테스트 전에 실패한 것이라 판정을 멈추지 않고 그 실행만 `Crashed`로 둠.
        assertEquals(RunResult.Crashed(0, beforeTests = true), tests.run("2", 30_000))
    }

    @Test
    fun `a stop recorded by the Gradle build is not a crash`(@TempDir dir: File) {
        val tests = ForkedTests(
            java = File(ProcessHandle.current().info().command().get()),
            classpath = System.getProperty("java.class.path").split(File.pathSeparator).map(::File),
            workDir = dir, rootDir = dir, mainClass = FakeTestRun::class.java.name, requireClasspathCheck = true,
        )
        assertEquals(RunResult.StoppedByGradle(GradleStop.TASK_TIMEOUT, 5_000), tests.run("gradle-task-timeout", 30_000))
        assertEquals(RunResult.StoppedByGradle(GradleStop.TASK_TIMEOUT, null), tests.run("gradle-task-timeout-malformed", 30_000))
        assertEquals(RunResult.StoppedByGradle(GradleStop.LOCK_TIMEOUT, null), tests.run("gradle-lock-timeout", 30_000))
        val unknown = "unknown-gradle-stop"
        assertEquals(RunResult.Crashed(19), tests.run(unknown, 30_000))
        val log = File(dir, "crashes").listFiles().orEmpty().single()
        assertTrue(tests.testsRunningWhenInterrupted(unknown).single().endsWith(log.absolutePath))
        assertEquals("nested build failed", log.readLines().last())
        // 멈춤 기록 없이 끝난 실행은 테스트 전에 끝난 `Crashed`임.
        assertEquals(RunResult.Crashed(0, beforeTests = true), tests.run("2", 30_000))
    }

    @Test
    fun `a stop recorded before mutakt's own limit killed the run is not a timeout`(@TempDir dir: File) {
        val tests = ForkedTests(
            java = File(ProcessHandle.current().info().command().get()),
            classpath = System.getProperty("java.class.path").split(File.pathSeparator).map(::File),
            workDir = dir, rootDir = dir, mainClass = FakeTestRun::class.java.name, requireClasspathCheck = true,
        )
        // 30초는 JVM이 뜨는 데 쓸 여유임. 시나리오는 기록을 남긴 뒤 영원히 막히므로 이 시간 뒤에 제한에 걸림.
        assertEquals(RunResult.StoppedByGradle(GradleStop.LOCK_TIMEOUT, null), tests.run("gradle-stop-then-linger", 30_000))
    }

    @Test
    fun `a run that wrote its result but is slow to exit is judged by its result`(@TempDir dir: File) {
        // 30초는 JVM이 뜨는 데 쓸 여유임. 시나리오가 영원히 막혀 결과와 무관하게 이 시간 뒤에 결과 파일을 읽음.
        assertEquals(RunResult.Finished(succeeded = 1, failed = 0), forkedTests(dir).run("result-then-hang", 30_000))
    }

    @Test
    fun `a truncated failure at the deadline is rejected and its assertion evidence is discarded`(@TempDir dir: File) {
        val tests = forkedTests(dir)
        assertTrue(tests.run("staged-only", null) is RunResult.InvalidResult)
        val outcome = tests.run("partial-failure", 30_000)
        assertEquals(RunResult.InvalidResult("incomplete test failure payload"), outcome)
        val evidence = File(dir, "failures.tsv")
        tests.writeFailureLog(evidence)
        assertFalse(evidence.exists())
    }

    @Test
    fun `a nested build that fails before its tests is a crash of that run and names its own log`(@TempDir dir: File) {
        val warnings = Collections.synchronizedList(mutableListOf<String>())
        val tests = ForkedTests(
            java = File(ProcessHandle.current().info().command().get()),
            classpath = System.getProperty("java.class.path").split(File.pathSeparator).map(::File),
            workDir = dir, rootDir = dir, mainClass = FakeTestRun::class.java.name, requireClasspathCheck = true,
            warn = { warnings += it },
        )

        // 준비 태스크 실패처럼 클래스패스 기록 없이 출력만 남기고 끝남.
        assertEquals(RunResult.Crashed(19, beforeTests = true), tests.run("noisy-crash", 30_000))

        val log = File(dir, "crashes").listFiles()!!.single()
        assertTrue(log.readText().contains("diagnostic tail retained"))
        assertTrue(tests.testsRunningWhenInterrupted("noisy-crash").any { log.absolutePath in it })
        val warning = warnings.single()
        assertTrue(log.absolutePath in warning && "noisy-crash" in warning && "before the test task started" in warning, warning)
        assertFalse("baseline.log" in warning, warning)
        // 클래스패스 기록이 틀린 실행은 여전히 판정을 멈춤.
        assertThrows(IllegalStateException::class.java) { tests.run("classpath-defeated", 30_000) }
    }

    @Test
    fun `a result whose publication finishes just after the deadline is read`(@TempDir dir: File) {
        val tests = forkedTests(dir)
        File(dir, "publish-late-start.txt").writeText(System.currentTimeMillis().toString())

        assertEquals(RunResult.Finished(succeeded = 1, failed = 0), tests.run("publish-late", PUBLISH_LATE_LIMIT_MILLIS))
        // 끝내 옮기지 못한 결과는 잠깐 기다린 뒤 틀린 결과임.
        val stuck = tests.run("staged-then-hang", 5_000)
        assertEquals(RunResult.InvalidResult("test result publication did not finish"), stuck)
    }

    @Test
    fun `a task timeout the nested build could not clear is reported once with its reason`(@TempDir dir: File) {
        val warnings = Collections.synchronizedList(mutableListOf<String>())
        val tests = ForkedTests(
            java = File(ProcessHandle.current().info().command().get()),
            classpath = System.getProperty("java.class.path").split(File.pathSeparator).map(::File),
            workDir = dir, rootDir = dir, mainClass = FakeTestRun::class.java.name, requireClasspathCheck = true,
            warn = { warnings += it },
        )

        repeat(2) {
            assertEquals(RunResult.Finished(succeeded = 1, failed = 0), tests.run("timeout-not-cleared", 30_000))
            assertEquals(1, warnings.size, "the first affected run should warn and subsequent runs should stay quiet")
        }

        val warning = warnings.single()
        assertTrue("could not remove the timeout of the test task" in warning && "property is final" in warning, warning)
        // 실행 디렉터리는 기록을 읽은 뒤 지움.
        assertTrue(dir.listFiles()!!.none { it.name.startsWith("run-") }, dir.listFiles()!!.toList().toString())
    }

    @Test
    fun `a Gradle run that times out after its tests started is a timeout`(@TempDir dir: File) {
        val tests = ForkedTests(
            java = File(ProcessHandle.current().info().command().get()),
            classpath = System.getProperty("java.class.path").split(File.pathSeparator).map(::File),
            workDir = dir, rootDir = dir, mainClass = FakeTestRun::class.java.name, requireClasspathCheck = true,
        )

        assertEquals(RunResult.TimedOut, tests.run("record-then-hang", 30_000))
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
    fun `a mutant run starts when the runner's working directory is near the Windows path limit`(@TempDir dir: File) {
        // 러너는 test 태스크의 workingDir(기본은 모듈 디렉터리)에서 돎. Windows에서 이 경로가 244자 이상이면
        // Redirect.DISCARD로는 변이체 실행의 출력을 버리지 못함. 259자부터는 Windows가 그 디렉터리에서 프로세스를
        // 띄우지 않아 그 사이 길이를 씀.
        val workingDir = File(dir, "d".repeat(250 - dir.path.length - 1)).apply { mkdirs() }
        val runner = ProcessBuilder(
            ProcessHandle.current().info().command().get(), "-cp", System.getProperty("java.class.path"),
            FakeMutantRunner::class.java.name, dir.path,
        ).directory(workingDir).redirectErrorStream(true).start()
        // 실패하면 러너가 던진 예외가 보임. 러너는 OS 기본 문자셋으로 찍음.
        val output = runner.inputStream.reader(nativeCharset).use { it.readText() }
        runner.waitFor()

        // JVM이 JAVA_TOOL_OPTIONS 같은 환경 변수를 받으면 그 안내를 먼저 찍어 끝만 비교함.
        assertTrue(output.endsWith(RunResult.Finished(1, 1, listOf("failed")).toString()), output)
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a long path on a network share is passed in the network form without the length limit`() {
        val rest = """server\share\""" + "d".repeat(300) + """\java-0.args"""

        assertEquals("""\\?\UNC\$rest""", launcherPath(File("""\\$rest""")))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `the Java launcher can read argument files at the Windows path length boundary`(@TempDir dir: File) {
        val parent = dir.toPath().toRealPath()
        for (length in listOf(259, 260)) {
            val nameLength = length - parent.toString().length - 1
            if (nameLength !in 1..255) abort<Unit>("the temporary directory cannot hold an argument file at length $length")
            val args = parent.resolve("a".repeat(nameLength))
            Files.writeString(args, "-version\n")
            val output = File(dir, "launcher-$length.log")
            val java = ProcessHandle.current().info().command().get()
            val process = ProcessBuilder(java, "@${launcherPath(args.toFile())}")
                .redirectErrorStream(true).redirectOutput(output).start()
            try {
                assertTrue(process.waitFor(20, TimeUnit.SECONDS))
                assertEquals(0, process.exitValue(), "Java could not read the $length-character argument file")
                assertTrue("version" in output.readText(), "Java did not process the argument file")
            } finally { if (process.isAlive) process.destroyForcibly().waitFor() }
        }
    }

    /** [dir]에서 한 번 돌리고 그 실행이 받은 임시 디렉터리를 돌려줌. 그 디렉터리는 실행이 끝나면 지워져야 함. */
    private fun runTmpDir(dir: File, vararg jvmArgs: String): File {
        val tests = forkedTests(dir, jvmArgs = jvmArgs.toList())
        assertEquals(RunResult.Finished(succeeded = 1, failed = 0), tests.run("tmpdir", 30_000))
        val tmpDir = File(File(dir, "seen-tmpdir.txt").readText())
        assertFalse(tmpDir.exists(), "the temp directory was left behind")
        return tmpDir
    }

    /** [dir]의 파일 시스템과 이 Windows가 읽기 전용 파일을 속성을 바꾸지 않고 지우는지. */
    private fun supportsReadOnlyDelete(dir: File): Boolean {
        val probe = File(dir, "probe.txt").apply { writeText("probe") }.apply { setReadOnly() }
        return WindowsFiles.deleteIgnoringReadOnly(probe.toPath()).also { probe.setWritable(true); probe.delete() }
    }

    /** [tmp]에 남은 것. 임시 디렉터리의 기록 디렉터리는 빼고, 그 안에 남은 기록은 넣음. */
    private fun leftovers(tmp: File): List<String> =
        tmp.list().orEmpty().filter { !it.startsWith(RunTempDirectories.LEDGER_PREFIX) } + records(tmp)

    private fun records(tmp: File): List<String> =
        tmp.listFiles().orEmpty().filter { it.name.startsWith(RunTempDirectories.LEDGER_PREFIX) && it.isDirectory }
            .flatMap { ledger -> ledger.list().orEmpty().map { "${ledger.name}/$it" } }

    /** 다른 JVM이 [tmp]에 임시 디렉터리를 만들어 기록하고 지우지 않은 채 끝남. 그 디렉터리를 돌려줌. */
    private fun abandonTempDirectory(tmp: File): File {
        val runner = ProcessBuilder(
            ProcessHandle.current().info().command().get(), "-cp", System.getProperty("java.class.path"),
            FakeAbandoningRunner::class.java.name, tmp.path,
        ).start()
        val output = runner.inputStream.reader(nativeCharset).use { it.readText() }
        assertEquals(0, runner.waitFor(), output)
        return File(output.lines().last { it.isNotBlank() }).also { assertTrue(it.isDirectory, output) }
    }

    private fun startRunner(work: File, tmp: File): Process = ProcessBuilder(
        ProcessHandle.current().info().command().get(), "-cp", System.getProperty("java.class.path"),
        FakeRunner::class.java.name, work.path, tmp.path,
    ).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()

    /** [work]에서 실행을 돌리던 러너를 강제로 끝내고, 그 테스트 JVM이 [tmp] 아래 임시 디렉터리에 남긴 표식을 돌려줌. */
    private fun killRunnerMidway(work: File, tmp: File): File {
        val runner = startRunner(work, tmp)
        try {
            return waitForMarker(tmp)
        } finally {
            runner.destroyForcibly().waitFor()
        }
    }

    private fun waitForMarker(dir: File): File {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (System.nanoTime() < deadline) {
            // 실행 디렉터리가 훑는 도중에 생기고 사라질 수 있음. 그 한 번은 건너뛰고 다시 훑음.
            runCatching { dir.walkTopDown().firstOrNull { it.name == "marker" } }.getOrNull()?.let { return it }
            Thread.sleep(50)
        }
        error("the test JVM did not leave its marker")
    }
}

/** 보조 프로세스를 번호와 시작 시각(ms)으로 적음. 번호만 적으면 끝난 뒤 다른 프로세스가 같은 번호를 받아도 구별하지 못함. */
private fun processId(process: ProcessHandle): String =
    "${process.pid()} ${process.info().startInstant().map { it.toEpochMilli() }.orElse(-1L)}"

/**
 * [processId]로 적은 보조 프로세스. 번호가 같아도 시작 시각이 다르면 다른 프로세스라 없는 것으로 봄. 바쁜 PC에서는
 * 끝난 프로세스의 번호를 곧 다른 프로세스가 받아, 번호만 보면 남지 않은 보조 프로세스를 살아 있다고 보고 남의 프로세스를 끝냄.
 */
private fun helperProcess(id: String): java.util.Optional<ProcessHandle> {
    val (pid, started) = id.trim().split(" ").map { it.toLong() }
    return ProcessHandle.of(pid).filter { sameStart(started, it.info().startInstant().map { s -> s.toEpochMilli() }.orElse(-1L)) }
}

/**
 * 같은 프로세스의 시작 시각인지 봄. 어느 쪽이든 읽지 못했으면(-1) 번호만으로 판단함(예전처럼 엄격함 쪽). Linux는 부팅 시각을
 * 초 단위로 읽어 JVM마다 1초까지 다를 수 있어 그만큼 허용함. 번호를 받은 다른 프로세스가 1초 안에 시작할 일은 없음.
 */
private fun sameStart(recorded: Long, actual: Long): Boolean =
    recorded < 0 || actual < 0 || kotlin.math.abs(recorded - actual) <= 1000

/** 시작 시각을 양쪽 다 읽었고 맞는 보조 프로세스만. 강제로 끝낼 때만 씀. 확실하지 않으면 남의 프로세스일 수 있어 건드리지 않음. */
private fun certainHelper(id: String): java.util.Optional<ProcessHandle> {
    val (pid, started) = id.trim().split(" ").map { it.toLong() }
    return ProcessHandle.of(pid).filter {
        val actual = it.info().startInstant().map { s -> s.toEpochMilli() }.orElse(-1L)
        started >= 0 && actual >= 0 && kotlin.math.abs(started - actual) <= 1000
    }
}
