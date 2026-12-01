package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ConcurrentMutateTest {
    @Test
    fun `a second mutate of the same project fails without touching the running one`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        val started = File(dir, "started")
        val release = File(dir, "release")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        // mutate의 실행마다 표식을 남기고, 풀어 줄 때까지 기다림. 그동안 같은 프로젝트의 두 번째 mutate를 띄움.
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertFalse
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            import java.io.File
            class AgeTest {
                @Test fun adult() {
                    if (System.getProperty("mutakt.mutant") != null) {
                        File("${started.invariantSeparatorsPath}").createNewFile()
                        val deadline = System.currentTimeMillis() + 300_000
                        while (!File("${release.invariantSeparatorsPath}").exists() && System.currentTimeMillis() < deadline) {
                            Thread.sleep(50)
                        }
                    }
                    assertTrue(isAdult(18))
                    assertFalse(isAdult(17))
                }
            }
            """,
        )
        val threads = Executors.newSingleThreadExecutor()
        try {
            val first = threads.submit<String> { sample.gradle("mutate", "-Pmutakt=true").build().output }
            val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(5)
            while (!started.exists() && !first.isDone && System.nanoTime() < deadline) Thread.sleep(100)
            assertTrue(started.exists(), "the first mutate did not start its tests")
            val runDirs = File(dir, "build/tmp/mutate").list()!!.filter { it.startsWith("run-") }
            val argFiles = File(dir, "build/tmp/mutate").listFiles()!!.filter { it.name.endsWith(".args") || it.name.endsWith(".txt") }
                .associate { it.name to it.readText() }

            // 태스크가 확인하는 러너 잠금을 실제 러너가 쥐고 있음. 두 구현이 같은 잠금을 쓰는지 봄.
            val locks = MutateLockFiles(dir, File(dir, "build/tmp/mutate"))
            assertEquals(null, MutateFileLock.acquire(locks.runner), "the running runner does not hold the lock the task checks")

            val second = sample.gradle("mutate", "-Pmutakt=true").buildAndFail().output

            assertTrue("another mutate of this project is running" in second, second)
            assertTrue(runDirs.isNotEmpty() && runDirs.all { File(dir, "build/tmp/mutate/$it").isDirectory }, "the first run's directory was deleted")
            assertEquals(argFiles, argFiles.keys.associateWith { File(dir, "build/tmp/mutate/$it").readText() }, "the first run's files were overwritten")

            release.createNewFile()
            first.get(10, TimeUnit.MINUTES)
            val statuses = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] }
            assertTrue(statuses.isNotEmpty() && statuses.all { it == "KILLED" }, statuses.toString())
        } finally {
            release.createNewFile()
            threads.shutdown()
            threads.awaitTermination(10, TimeUnit.MINUTES)
        }
    }


    /**
     * 러너가 도는 동안 `mutate`의 잠금 파일을 지우거나 바꿈. POSIX에서는 쥔 잠금 파일도 지워져 다른 실행이 같은 이름에 새 잠금을
     * 잡을 수 있음. [lost]는 `.gradle`을 지울 때처럼 잠금 디렉터리 전체, 태스크 잠금 파일 하나(러너가 그 값으로 지켜봄)를 지우거나
     * 새 파일로 바꾼 것, `clean`처럼 작업 디렉터리를 지운 것임. 러너가 알아채 테스트 JVM을 끝내고, `mutate`는 결과 없이 실패해야 함.
     */
    @ParameterizedTest
    @ValueSource(strings = ["lock directory", "task lock", "task lock replaced", "working directory"])
    @DisabledOnOs(OS.WINDOWS)
    fun `mutate stops without results when a lock file of the run is deleted or replaced`(lost: String, @TempDir dir: File) {
        val sample = SampleProject(dir)
        val started = File(dir, "started")
        val release = File(dir, "release")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        // 실행마다 테스트 JVM의 PID를 남기고 풀어 줄 때까지 기다림. 첫 실행(변이체 없음)에서 잠금을 지움.
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            import java.io.File
            class AgeTest {
                @Test fun adult() {
                    File("${started.invariantSeparatorsPath}.part").writeText(ProcessHandle.current().pid().toString())
                    File("${started.invariantSeparatorsPath}.part").renameTo(File("${started.invariantSeparatorsPath}"))
                    val deadline = System.currentTimeMillis() + 300_000
                    while (!File("${release.invariantSeparatorsPath}").exists() && System.currentTimeMillis() < deadline) {
                        Thread.sleep(50)
                    }
                    assertTrue(isAdult(18))
                }
            }
            """,
        )
        val threads = Executors.newSingleThreadExecutor()
        try {
            val run = threads.submit<String> { sample.gradle("mutate", "-Pmutakt=true").buildAndFail().output }
            val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(5)
            while (!started.exists() && !run.isDone && System.nanoTime() < deadline) Thread.sleep(100)
            assertTrue(started.exists(), "mutate did not start its tests")
            val testJvm = ProcessHandle.of(started.readText().toLong()).orElseThrow()

            val work = File(dir, "build/tmp/mutate")
            val locks = MutateLockFiles(dir, work)
            when (lost) {
                "lock directory" -> assertTrue(File(dir, ".gradle/mutakt/locks").deleteRecursively())
                "task lock" -> Files.delete(locks.task.toPath())
                "task lock replaced" -> replace(locks.task)
                "working directory" -> work.deleteRecursively().also { assertFalse(locks.localRunner.exists()) }
            }

            val output = run.get(3, TimeUnit.MINUTES)
            assertTrue("was deleted or replaced while this run held it" in output, output)
            assertTrue("was deleted or replaced while :mutate ran" in output, output)
            runCatching { testJvm.onExit().get(30, TimeUnit.SECONDS) }
            assertFalse(testJvm.isAlive, "the test JVM kept running after the lock was lost")
            assertFalse(File(dir, "build/mutakt/report.tsv").exists() || File(dir, "build/mutakt/run-metadata.tsv").exists())
        } finally {
            release.createNewFile()
            threads.shutdown()
            threads.awaitTermination(10, TimeUnit.MINUTES)
        }
    }

    /**
     * `mutate`가 러너를 띄우기 전, 태스크 잠금만 쥐고 준비하는 동안 그 잠금 파일을 지우거나 바꿈. 그때는 러너 잠금을 아무도
     * 쥐지 않아 다른 `mutate`가 새 잠금을 잡고 시작할 수 있음. 이 `mutate`는 러너를 띄우지 않고 결과 없이 실패해야 함.
     *
     * 준비 중에 멈추려고 태스크가 차례로 쓰는 두 인자 파일 자리에 FIFO를 둠. FIFO는 읽는 쪽이 열 때까지 쓰는 쪽이 열지 못함.
     * 첫 FIFO를 끝까지 읽은 뒤에는 태스크가 둘째 FIFO 앞에서 멈춰 있고, 둘째를 읽으면 이어 감.
     */
    @ParameterizedTest
    @ValueSource(strings = ["deleted", "replaced"])
    @DisabledOnOs(OS.WINDOWS)
    fun `mutate fails before starting its runner when its task lock is lost while it prepares`(lost: String, @TempDir dir: File) {
        val sample = SampleProject(dir)
        val ran = File(dir, "tests-ran")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            import java.io.File
            class AgeTest {
                @Test fun adult() {
                    File("${ran.invariantSeparatorsPath}").createNewFile()
                    assertTrue(isAdult(18))
                }
            }
            """,
        )
        val work = File(dir, "build/tmp/mutate").apply { mkdirs() }
        val fifos = listOf(File(work, "test-class-names.txt"), File(work, "test-classpath.txt"))
        fifos.forEach { assertEquals(0, ProcessBuilder("mkfifo", it.path).inheritIO().start().waitFor()) }
        val threads = Executors.newFixedThreadPool(2)
        try {
            val run = threads.submit<String> { sample.gradle("mutate", "-Pmutakt=true").buildAndFail().output }
            fun drain(fifo: File) = threads.submit<String> { fifo.readText() }.get(5, TimeUnit.MINUTES)
            assertTrue(drain(fifos[0]).isNotBlank(), "mutate did not write the test class names")
            val taskLock = MutateLockFiles(dir, work).task
            if (lost == "deleted") Files.delete(taskLock.toPath()) else replace(taskLock)
            drain(fifos[1])

            val output = run.get(3, TimeUnit.MINUTES)
            assertTrue("${taskLock.name} was deleted or replaced while :mutate ran" in output, output)
            assertFalse("while this run held it" in output, "the runner was started: $output")
            assertFalse(ran.exists(), "tests ran after the task lock was lost")
            assertFalse(File(dir, "build/mutakt/report.tsv").exists() || File(dir, "build/mutakt/run-metadata.tsv").exists())
        } finally {
            threads.shutdown()
            try {
                // 읽기와 쓰기를 함께 열어 대기 중인 쪽을 깨운 뒤, 다음 작업이 같은 FIFO에서 기다리지 않게 경로를 지운다.
                for (fifo in fifos) {
                    val path = fifo.toPath()
                    Files.newByteChannel(path, StandardOpenOption.READ, StandardOpenOption.WRITE).use { Files.delete(path) }
                }
            } finally {
                assertTrue(
                    threads.awaitTermination(10, TimeUnit.MINUTES),
                    "the Gradle build and FIFO reader must finish before temp directory cleanup",
                )
            }
        }
    }

    /** [file]을 같은 이름의 새 파일로 바꿈. 지운 자리에 다른 실행이 새 잠금 파일을 만든 것과 같음. */
    private fun replace(file: File) {
        val replacement = Files.createTempFile(file.parentFile.toPath(), "replacement", ".tmp")
        Files.move(replacement, file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    /**
     * 다른 러너가 쥔 잠금 하나만 남은 채 `mutate`를 돌림. [runner]는 Gradle이 사라진 뒤 아직 끝나지 않은 러너(`.gradle`의
     * 러너 잠금)나 직접 띄운 러너(작업 디렉터리의 잠금)임.
     *
     * 잠금이 지키는 것은 그 러너의 작업 파일임. 선언한 출력(지난 실행이 내놓은 결과 파일)은 Gradle이 실행 기록이 없으면
     * 태스크보다 먼저 지울 수 있어, 기록이 없을 때(cold)는 작업 파일만, 기록이 있을 때(warm)는 결과 파일까지 봄.
     */
    @ParameterizedTest(name = "{0}, {1} history")
    @CsvSource("outlived its build, cold", "outlived its build, warm", "started by hand, cold", "started by hand, warm")
    fun `mutate does not touch the working files of another runner`(runner: String, history: String, @TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            class AgeTest {
                @Test fun adult() = assertTrue(isAdult(18))
            }
            """,
        )
        if (history == "warm") sample.gradle("mutate", "-Pmutakt=true").build()
        val work = File(dir, "build/tmp/mutate")
        val report = File(dir, "build/mutakt/report.tsv").apply { parentFile.mkdirs(); writeText("published by the other run\n") }
        // 다른 러너가 읽고 쓰는 작업 파일.
        val working = mapOf(
            File(work, "java-0.args") to "read by the other runner",
            File(work, "report.tsv") to "verdicts the other runner reached\n",
            File(work, "run-other/command.bin") to "the other runner's test JVM",
        ).onEach { (file, text) -> file.parentFile.mkdirs(); file.writeText(text) }
        val locks = MutateLockFiles(dir, work)
        val held = MutateFileLock.acquire(if (runner == "started by hand") locks.localRunner else locks.runner)!!
        val output = held.use { sample.gradle("mutate", "-Pmutakt=true").buildAndFail().output }

        working.forEach { (file, text) -> assertEquals(text, file.takeIf { it.exists() }?.readText(), "$file was changed") }
        assertTrue("runner from an earlier or separate run of this project is still running" in output, output)
        println("mutakt-test: $runner, $history history: published report kept = ${report.exists()}")
        if (history == "warm") assertEquals("published by the other run\n", report.readText(), "the report was deleted")
    }
}
