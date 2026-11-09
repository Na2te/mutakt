package dev.mutakt.runner

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.ProcessBuilder.Redirect
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.SPARSE
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.streams.toList

private val java = ProcessHandle.current().info().command().get()
private val classpath = System.getProperty("java.class.path")

/** [EndlessTest]가 시작 표식을 남길 파일의 경로를 넘기는 시스템 프로퍼티. */
private const val MARKER_PROPERTY = "mutakt.test.marker"

/**
 * [MainTest]의 러너가 띄우는 테스트. 표식을 남기고 끝없이 기다림.
 *
 * 이 모듈의 `test` 태스크에서 돌면 빌드가 끝나지 않음. 그래서 표식 경로를 받았을 때만 돎.
 */
@EnabledIfSystemProperty(named = MARKER_PROPERTY, matches = ".+")
class EndlessTest {
    @Test
    fun run() {
        File(System.getProperty(MARKER_PROPERTY)).writeText("started")
        Thread.sleep(Long.MAX_VALUE)
    }
}

/** [MainTest]가 띄웠다가 강제로 끝내는 Gradle 데몬 대역. `mutate` 태스크처럼 받은 인자로 러너를 띄우고 기다림. */
object FakeGradleDaemon {
    @JvmStatic
    fun main(args: Array<String>) {
        ProcessBuilder(listOf(java, "-cp", classpath, "dev.mutakt.runner.MainKt") + args).inheritIO().start().waitFor()
    }
}

class MainTest {
    @Test
    fun `the runner and its test JVM end when Gradle is killed`(@TempDir dir: File) {
        val marker = File(dir, "marker")
        val daemonCommand = listOf(java, "-cp", classpath, FakeGradleDaemon::class.java.name) + runnerArgs(dir, marker)
        val gradle = ProcessBuilder(daemonCommand).redirectErrorStream(true).redirectOutput(Redirect.DISCARD).start()
        // 기준 실행 중에 Gradle을 끝냄. 기준 실행에는 시간 제한이 없어서 러너가 Gradle을 지켜보지 않으면 계속 기다림.
        val started = try {
            waitForMarker(marker)
            gradle.descendants().toList()
        } finally {
            gradle.destroyForcibly().waitFor()
        }

        runCatching { CompletableFuture.allOf(*started.map { it.onExit() }.toTypedArray()).get(20, TimeUnit.SECONDS) }
        val left = started.filter { it.isAlive }
        destroyAll(left)
        assertEquals(emptyList<ProcessHandle>(), left, "the runner or its test JVM kept running after Gradle ended")
    }

    @Test
    fun `the end of a log too big for memory is still shown`(@TempDir dir: File) {
        val log = File(dir, "baseline.log")
        // 힙보다 긴 한 줄 뒤에 실패한 테스트가 남은 로그. 앞부분은 비워 둔 sparse 파일이라 디스크를 거의 차지하지 않음.
        Files.newByteChannel(log.toPath(), CREATE_NEW, WRITE, SPARSE).use {
            it.position(Runtime.getRuntime().maxMemory()).write(ByteBuffer.wrap("\nAgeTest > adult() FAILED\n".toByteArray()))
        }

        assertEquals(listOf("AgeTest > adult() FAILED"), logTail(log, 40))
    }

    @Test
    fun `the tail of an ordinary log is its last lines`(@TempDir dir: File) {
        // Windows의 테스트 JVM은 줄을 CRLF로 끝냄. 10줄은 40줄보다 짧아 첫 줄도 나와야 함. 200,000줄은 [logTail]이
        // 읽는 범위보다 큼.
        for (lines in listOf(10, 100, 200_000)) {
            val log = File(dir, "baseline.log")
            log.writeText((1..lines).joinToString("\r\n", postfix = "\r\n") { "줄 $it" })
            assertEquals((1..lines).map { "줄 $it" }.takeLast(40), logTail(log, 40))
        }
        assertEquals(emptyList<String>(), logTail(File(dir, "missing.log"), 40))
    }

    private fun runnerArgs(dir: File, marker: File): List<String> {
        // 변이체가 없으면 러너가 기준 실행 없이 끝남. 러너는 목록을 읽기만 해서 컴파일러 플러그인의 형식대로 직접 씀.
        val catalog = File(dir, "mutants.tsv")
            .apply { writeText("id\toperator\tfile\tline\tcolumn\n:#0\tNegateComparison\tA.kt\t1\t1\n") }
        val classpathFile = File(dir, "classpath.txt").apply { writeText(classpath.replace(File.pathSeparator, "\n")) }
        // 강제로 끝난 러너가 남기는 임시 디렉터리가 시스템 임시 디렉터리에 쌓이지 않게 [dir] 안에 둠.
        val jvmArgsFile = File(dir, "jvm-args.txt").apply { writeText("-D$MARKER_PROPERTY=$marker\u0000-Djava.io.tmpdir=$dir") }
        val classNamesFile = File(dir, "test-class-names.txt").apply { writeText(EndlessTest::class.java.name) }
        return listOf(
            "--catalog", catalog.path, "--report", File(dir, "report.tsv").path,
            "--classpath-file", classpathFile.path, "--jvm-args-file", jvmArgsFile.path, "--java", java,
            "--work-dir", dir.path, "--root-dir", dir.path, "--test-class-names-file", classNamesFile.path,
        )
    }

    private fun waitForMarker(marker: File) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        while (!marker.exists()) {
            check(System.nanoTime() < deadline) { "the runner did not start the test JVM" }
            Thread.sleep(50)
        }
    }
}
