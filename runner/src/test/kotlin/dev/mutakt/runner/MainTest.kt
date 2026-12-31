package dev.mutakt.runner

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.RandomAccessFile
import java.lang.ProcessBuilder.Redirect
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.SPARSE
import java.nio.file.StandardOpenOption.WRITE
import java.util.Properties
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.streams.toList

private val java = ProcessHandle.current().info().command().get()
private val classpath = System.getProperty("java.class.path")

private fun runnerCommand(args: List<String>, main: String = "dev.mutakt.runner.MainKt"): List<String> =
    listOfNotNull(java, System.getProperty("mutakt.testCoverageAgent"), "-cp", classpath, main) + args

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

@EnabledIfSystemProperty(named = MARKER_PROPERTY, matches = ".+")
class RecoveringControlTest {
    @Test fun mutantFailure() {
        if (!System.getProperty("mutakt.mutant").isNullOrEmpty()) {
            File(System.getProperty(MARKER_PROPERTY)).createNewFile()
            throw AssertionError("private mutant message")
        }
    }

    @Test fun controlFailure() {
        if (System.getProperty("mutakt.mutant").isNullOrEmpty() && File(System.getProperty(MARKER_PROPERTY)).delete()) {
            throw IllegalStateException("private control message")
        }
    }
}

@EnabledIfSystemProperty(named = MARKER_PROPERTY, matches = ".+")
class ArchitectureRuleFixture {
    @Test fun checkDependencies() {
        throw AssertionError(
            "Architecture Violation [Priority: MEDIUM]\n" +
                "Method <app.AgeKt.isAdult(int)> calls method <dev.mutakt.runtime.MutantSwitch.isMutantActive(int)>",
        )
    }
}

/** [MainTest]가 띄웠다가 강제로 끝내는 Gradle 데몬 대역. `mutate` 태스크처럼 받은 인자로 러너를 띄우고 기다림. */
object FakeGradleDaemon {
    @JvmStatic
    fun main(args: Array<String>) {
        ProcessBuilder(args.toList()).inheritIO().start().waitFor()
    }
}

/** Detect a normal exit, which would let shutdown hooks block the runner after its owner disappeared. */
internal object RunnerWithShutdownMarker {
    @JvmStatic
    fun main(args: Array<String>) {
        val marker = File(args.first())
        Runtime.getRuntime().addShutdownHook(Thread { marker.writeText("hook") })
        Class.forName("dev.mutakt.runner.MainKt").getMethod("main", Array<String>::class.java)
            .invoke(null, args.drop(1).toTypedArray())
    }
}

class LogTailEncodingTest {
    @Test
    fun explicitLogEncodingKeepsOnlyCompleteCharactersAtTheCut(@TempDir dir: File) {
        val log = File(dir, "cut.log")
        val limit = 8 * 1024
        val samples = listOf(Charsets.UTF_8 to "😀", Charset.forName("x-windows-949") to "한", Charset.forName("GB18030") to "😀")
        for ((encoding, character) in samples) {
            val bytes = character.toByteArray(encoding)
            for (kept in 1..bytes.size) {
                val prefix = "x".repeat(limit - kept)
                log.writeBytes((prefix + character + "tail\r\n").toByteArray(encoding))
                val expected = prefix + (if (kept == bytes.size) character else "") + "... (line cut)"
                assertEquals(expected, logTail(log, 1, explicitCharset = encoding).single(), "$encoding $kept")
            }
            // A partial character at the real end of a line is malformed input and must remain visible.
            log.writeBytes("failing test ".toByteArray() + bytes.copyOf(1))
            assertEquals("failing test �", logTail(log, 1, explicitCharset = encoding).single())
        }
    }

    @Test
    fun truncatedLogsKeepCorruptBytesInsideThePrefixAndDropOnlyAnIncompleteTail(@TempDir dir: File) {
        val log = File(dir, "corrupt.log")
        val prefix = "x".repeat(8190)
        log.writeBytes(byteArrayOf(0xff.toByte()) + (prefix + "한글").toByteArray())
        assertEquals("�$prefix... (line cut)", logTail(log, 1, explicitCharset = Charsets.UTF_8).single())
    }

    @Test
    fun mixedLogsDistinguishAnIncompleteNativeCharacterFromAnInvalidByte(@TempDir dir: File) {
        val log = File(dir, "mixed.log")
        val ms949 = Charset.forName("x-windows-949")
        val prefix = "x".repeat(8191)
        // 81 41 is a complete MS949 character. Its first byte cannot start a UTF-8 character.
        val native = byteArrayOf(0x81.toByte(), 0x41)
        val invalid = byteArrayOf(0xff.toByte(), 0x41)
        // Start each kind of recovery at offset zero within a line, after skipping the first log line.
        log.writeBytes("skip\n".toByteArray() + native + "!\r\n".toByteArray() + invalid + '\n'.code.toByte())
        assertEquals(listOf(native.toString(ms949) + "!", "�A"), logTail(log, 2, ms949))

        val cut = "... (line cut)"
        log.writeBytes(prefix.toByteArray() + native)
        assertEquals(prefix + cut, logTail(log, 1, ms949).single())
        log.writeBytes(prefix.dropLast(1).toByteArray() + native + 'x'.code.toByte())
        assertEquals(prefix.dropLast(1) + native.toString(ms949) + cut, logTail(log, 1, ms949).single())
        // UTF-8 rejects FF immediately. MS949 needs a second byte to report the error.
        log.writeBytes(prefix.toByteArray() + invalid)
        assertEquals(prefix + "�" + cut, logTail(log, 1).single())
        log.writeBytes(prefix.dropLast(1).toByteArray() + invalid + 'x'.code.toByte())
        assertEquals(prefix.dropLast(1) + "�A" + cut, logTail(log, 1, ms949).single())
        log.writeBytes(prefix.toByteArray() + native[0])
        assertEquals(prefix + "�", logTail(log, 1, ms949).single())
    }
}

class MainTest {
    @Test
    fun `losing the task lock while reporting an invalid catalog still stops the runner`(@TempDir dir: File) {
        val taskLock = File(dir, "task.lock").apply { writeText("held") }
        val empty = File(dir, "empty").apply { writeText("") }
        // Keep the runner in the error handler until the parent has seen the diagnostic.
        // The invalid ID is larger than the pipe, so the test needs no sleep or polling.
        val catalog = File(dir, "broken.tsv").apply {
            writeText("id\toperator\tfile\tline\tcolumn\n" + "x".repeat(2 * 1024 * 1024) + "\tGT\tA.kt\t1\t1\n")
        }
        val args = listOf(
            "--catalog", catalog.path, "--report", File(dir, "report.tsv").path,
            "--classpath-file", empty.path, "--jvm-args-file", empty.path,
            "--java", java, "--work-dir", File(dir, "work").path, "--root-dir", dir.path,
            "--lock-file", File(dir, "runner.lock").path, "--task-lock-file", taskLock.path, "--task-lock-token", "held",
        )
        val command = runnerCommand(args).toMutableList()
        // On Windows exercise the supported fallback for JVMs without the optional NOSHARE_DELETE option.
        if (WorkDirLock.DELETION_REFUSED) command.add(1, "--limit-modules=java.se,jdk.charsets")
        val child = ProcessBuilder(command).redirectErrorStream(true).start()
        try {
            val output = CompletableFuture.supplyAsync {
                child.inputStream.use { stream ->
                    val prefix = stream.readNBytes(4096).toString(Charsets.US_ASCII)
                    assertTrue("invalid mutant catalog" in prefix, prefix.take(500))
                    Files.delete(taskLock.toPath())
                    stream.readBytes().toString(Charsets.US_ASCII).takeLast(2048)
                }
            }
            val tail = output.get(60, TimeUnit.SECONDS)
            assertTrue(child.waitFor(30, TimeUnit.SECONDS))
            assertEquals(EXIT_LOCK_LOST, child.exitValue(), tail)
            assertTrue("was deleted or replaced while this run held it" in tail, tail)
        } finally {
            if (child.isAlive) child.destroyForcibly().waitFor()
        }
    }

    @Test
    fun `a competing CLI leaves the running snapshot and report alone`(@TempDir dir: File) {
        val marker = File(dir, "unexpected-start")
        val args = runnerArgs(dir, marker)
        val snapshot = File(dir, "$SNAPSHOT_DIR/active").apply { parentFile.mkdirs(); writeText("in use") }
        val report = File(dir, "report.tsv").apply { writeText("in progress") }
        checkNotNull(WorkDirLock.acquire(File(dir, WorkDirLock.FILE_NAME))).use { lock ->
            val diagnostic = runCli(dir, args, expectedExit = EXIT_WORK_DIR_BUSY)
            assertTrue("another mutation run is using" in diagnostic, diagnostic)
            assertTrue(lock.stillHeld())
            assertEquals("in use", snapshot.readText())
            assertEquals("in progress", report.readText())
            assertFalse(marker.exists())
        }
    }

    @Test
    fun `invalid timeout input releases the snapshot before a retry`(@TempDir dir: File) {
        val marker = File(dir, "unexpected-start")
        val args = runnerArgs(dir, marker)
        File(dir, "test-class-names.txt").writeText(" \n\t\n")
        val diagnostic = runCli(dir, args + listOf("--timeout-floor-millis", "one-second"), expectedExit = 1)
        assertTrue("one-second" in diagnostic, diagnostic)
        assertFalse(File(dir, SNAPSHOT_DIR).exists())
        assertFalse(File(dir, "report.tsv").exists())

        val retry = runCli(dir, args + listOf("--timeout-floor-millis", "1000"), expectedExit = 0)
        assertTrue("no test classes found" in retry, retry)
        assertEquals("", File(dir, "report.tsv").readText())
        assertFalse(marker.exists())
    }

    @Test
    fun `the CLI rejects a damaged catalog before launching tests`(@TempDir dir: File) {
        val marker = File(dir, "unexpected-start")
        val args = runnerArgs(dir, marker)
        File(dir, "mutants.tsv").appendText(":#0\tZeroReturn\tB.kt\t2\t1\n")
        val diagnostic = runCli(dir, args, expectedExit = 1)
        assertTrue("line 3" in diagnostic && "more than once" in diagnostic, diagnostic)
        assertFalse(File(dir, "report.tsv").exists())
        assertFalse(marker.exists())
    }

    @Test
    fun `a multibyte log newline is rejected before launching tests`(@TempDir dir: File) {
        val marker = File(dir, "unexpected-start")
        val args = runnerArgs(dir, marker) + listOf("--log-charset", "UTF-16")
        val diagnostic = runCli(dir, args, expectedExit = 1)
        assertTrue("logCharset must use ASCII-compatible line breaks" in diagnostic, diagnostic)
        assertFalse(File(dir, "report.tsv").exists())
        assertFalse(marker.exists())
    }

    @Test
    fun `a passing recovery retains the failed verification control and its owning mutant`(@TempDir dir: File) {
        val log = File(dir, "failures.tsv")
        val args = runnerArgs(dir, File(dir, "pending")) + listOf("--failure-log", log.path)
        File(dir, "test-class-names.txt").writeText(RecoveringControlTest::class.java.name)
        val output = File(dir, "console")
        val runner = ProcessBuilder(runnerCommand(args))
            .redirectErrorStream(true).redirectOutput(output).start()
        try {
            assertTrue(runner.waitFor(90, TimeUnit.SECONDS))
            assertEquals(0, runner.exitValue(), output.readText())
        } finally { if (runner.isAlive) runner.destroyForcibly().waitFor() }
        assertTrue("mutakt: judged 1 of 1 mutant" in output.readLines(), output.readText())
        assertEquals(Status.UNSTABLE, MutationReport.read(File(dir, "report.tsv")).single().status)
        assertTrue("private control message" !in File(dir, "baseline.log").readText())
        val rows = log.readLines().drop(1).map { it.split('\t') }
        assertEquals(listOf("failure", "control_failure"), rows.map { it.first() })
        val control = rows.last()
        assertEquals(listOf(":#0", "1"), control.subList(1, 3))
        assertTrue(control[3].endsWith("[method:controlFailure()]"), control.toString())
        assertEquals("java.lang.IllegalStateException", control[4])
        assertTrue(control[5].matches(Regex(Regex.escape(RecoveringControlTest::class.java.name) + ":[1-9][0-9]*")))
        assertTrue("private" !in log.readText())
    }

    @Test
    fun `a failed direct baseline reports the Gradle test settings to check`(@TempDir dir: File) {
        val marker = File(dir, "fail-control").apply { createNewFile() }
        val args = runnerArgs(dir, marker)
        File(dir, "test-class-names.txt").writeText(RecoveringControlTest::class.java.name)

        val diagnostic = runCli(dir, args, expectedExit = 1)
        assertTrue("tests fail without any mutant" in diagnostic, diagnostic)
        assertTrue("full output of the test run without mutants: ${File(dir, "baseline.log")}" in diagnostic, diagnostic)
        assertTrue("check its forkEvery, maxParallelForks, doFirst and doLast" in diagnostic,
            "the direct baseline failure did not identify the Gradle test settings to check")
        assertFalse("an architecture rule rejects" in diagnostic, diagnostic)
        assertFalse(File(dir, "report.tsv").exists())
    }

    @Test
    fun `the CLI explains a baseline architecture rule that rejects instrumentation`(@TempDir dir: File) {
        val args = runnerArgs(dir, File(dir, "started")) + listOf(
            "--log-charset", "UTF-8", "--test-timeout-millis", "30000",
            "--test-max-parallel-forks", "2", "--test-filter-timeout-multiplier", "2",
        )
        File(dir, "classpath.txt").appendText("\n \n")
        File(dir, "jvm-args.txt").appendText("\u0000")
        File(dir, "test-class-names.txt").writeText("\n${ArchitectureRuleFixture::class.java.name}\n\t\n")
        val diagnostic = runCli(dir, args, expectedExit = 1)
        assertTrue("an architecture rule rejects dev.mutakt.runtime.MutantSwitch" in diagnostic, diagnostic)
        assertTrue("allow \"dev.mutakt.runtime..\"" in diagnostic, diagnostic)
        assertFalse(File(dir, "report.tsv").exists())
    }

    @Test
    fun `the CLI reports missing test classes and applies the configured empty discovery policy`(@TempDir dir: File) {
        val empty = File(dir, "empty").apply { mkdirs() }
        val reason = File(empty, "details/not-judged.txt")
        val emptyArgs = runnerArgs(empty, File(empty, "started")) + listOf("--not-judged", reason.path)
        File(empty, "test-class-names.txt").writeText("")
        val noClasses = runCli(empty, emptyArgs, expectedExit = 0)
        assertEquals("no test classes found, so 1 mutant is not judged", reason.readText())
        assertTrue(reason.readText() in noClasses, noClasses)
        assertEquals("", File(empty, "report.tsv").readText())

        val helper = File(dir, "helper").apply { mkdirs() }
        val helperReason = File(helper, "details/not-judged.txt")
        val args = runnerArgs(helper, File(helper, "started")) + listOf("--not-judged", helperReason.path)
        File(helper, "test-class-names.txt").writeText(FakeRunIdChild::class.java.name)
        File(helper, "mutants.tsv").appendText(":#1\tNegateComparison\tA.kt\t2\t1\n")
        val strict = runCli(helper, args, expectedExit = 1)
        assertTrue("no tests were discovered, and the test task requires a match" in strict, strict)
        assertFalse(helperReason.exists())
        assertFalse(File(helper, "report.tsv").exists())

        val allowed = runCli(helper, args + listOf("--fail-on-empty-discovery", "false"), expectedExit = 0)
        assertEquals("no test classes with runnable tests were discovered, so 2 mutants are not judged", helperReason.readText())
        assertTrue(helperReason.readText() in allowed, allowed)
        assertEquals("", File(helper, "report.tsv").readText())
    }

    @Test
    fun `allowing empty discovery still reports a failure in the engine root`(@TempDir dir: File) {
        val reason = File(dir, "not-judged.txt")
        val args = runnerArgs(dir, File(dir, "started")) + listOf(
            "--include-engines", "startup-failure", "--fail-on-empty-discovery", "false", "--not-judged", reason.path,
        )
        File(dir, "classpath.txt").appendText("\n" + startupFailureEngineClasspath(dir).absolutePath)
        File(dir, "test-class-names.txt").writeText(FakeRunIdChild::class.java.name)
        val diagnostic = runCli(dir, args, expectedExit = 1)
        assertTrue("tests fail without any mutant" in diagnostic, diagnostic)
        assertTrue("engine startup failed" in diagnostic, diagnostic)
        assertFalse(reason.exists())
        assertFalse(File(dir, "report.tsv").exists())
    }

    @Test
    fun `a selected class missing from the copy fails before the baseline and releases the snapshot`(@TempDir dir: File) {
        val args = runnerArgs(dir, File(dir, "started"))
        File(dir, "test-class-names.txt").writeText("sample.MissingTest")
        val diagnostic = runCli(dir, args, expectedExit = 1)
        assertTrue("test classes [sample.MissingTest] are not in the test classpath mutakt copied" in diagnostic, diagnostic)
        assertFalse(File(dir, SNAPSHOT_DIR).exists())
        assertFalse(File(dir, "baseline.log").exists())
        assertFalse(File(dir, "report.tsv").exists())
    }

    @Test
    fun `standalone runner protects a catalog that looks like a previous crash log`(@TempDir dir: File) {
        val args = runnerArgs(dir, File(dir, "started")).toMutableList()
        val catalog = File(dir, "crashes/" + "a".repeat(64) + ".log").apply {
            parentFile.mkdirs()
            writeText("authorized input")
        }
        args[args.indexOf("--catalog") + 1] = catalog.path
        val diagnostic = runCli(dir, args, expectedExit = 1)
        assertTrue("outside the crash log directory" in diagnostic, diagnostic)
        assertEquals("authorized input", catalog.readText())
    }

    @Test
    fun `standalone runner preserves existing files and rejects aliased diagnostic outputs`(@TempDir dir: File) {
        val args = runnerArgs(dir, File(dir, "started"))
        File(dir, "test-class-names.txt").writeText("")
        val existing = File(dir, "failures.tsv").apply { writeText("previous results\n") }
        val unused = File(dir, "new-failures.tsv")
        val checksum = File(dir, "failures.sha256")
        val report = File(dir, "report.tsv")
        val reportAlias = File(dir, "./report.tsv")

        fun rejects(log: File, digest: File, conflict: File) {
            val diagnostics = listOf("--failure-log", log.path, "--failure-log-checksum", digest.path)
            val diagnostic = runCli(dir, args + diagnostics, expectedExit = 1)
            assertTrue("the assertion failure log requires a separate unused file: $conflict" in diagnostic, diagnostic)
            assertFalse(File(dir, "baseline.log").exists(), "the baseline started")
            assertFalse(report.exists(), "the runner wrote its report")
        }
        rejects(existing, checksum, existing)
        assertEquals("previous results\n", existing.readText())
        assertFalse(checksum.exists())

        rejects(unused, reportAlias, reportAlias)
        assertFalse(unused.exists())
    }

    @Test
    fun `an architecture violation naming MutantSwitch is recognized`(@TempDir dir: File) {
        val rule = "Architecture Violation [Priority: MEDIUM] - Rule 'classes should only depend on ...' was violated (1 times):"
        val call = "Method <app.AgeKt.isAdult(int)> calls method <dev.mutakt.runtime.MutantSwitch.isMutantActive(int)>"
        fun log(vararg lines: String) = File(dir, "baseline-${lines.contentHashCode()}.log").apply { writeText(lines.joinToString("\n")) }

        assertTrue(architectureRuleRejectsMutantSwitch(log(rule, call)))
        // 규칙 위반이 사용자 코드에만 있거나 MutantSwitch가 다른 맥락이면 안내하지 않음.
        assertEquals(false, architectureRuleRejectsMutantSwitch(log(rule, "Method <app.BadKt.bad()> calls <java.util.UUID.randomUUID()>")))
        assertEquals(false, architectureRuleRejectsMutantSwitch(log("AssertionFailedError", call)))
        assertEquals(false, architectureRuleRejectsMutantSwitch(File(dir, "missing.log")))
    }

    @Test
    fun `an explicit charset resolves bytes that are valid in two encodings`(@TempDir dir: File) {
        val log = File(dir, "ambiguous.log")
        val bytes = byteArrayOf(0xc2.toByte(), 0xa3.toByte())
        log.writeBytes(bytes)
        val native = Charset.forName("MS949")
        assertEquals(listOf(bytes.toString(Charsets.UTF_8)), logTail(log, 1, native))
        assertEquals(listOf(bytes.toString(native)), logTail(log, 1, native, native))
    }

    @Test
    @EnabledIfSystemProperty(named = "mutakt.testGradleHome", matches = ".+")
    fun `a skipped nested Gradle test writes an empty report and the reason`(@TempDir dir: File) {
        val project = File(dir, "project").apply { mkdir() }
        File(project, "settings.gradle").writeText("rootProject.name = 'skipped'")
        File(project, "build.gradle").writeText("plugins { id 'java' }\ntest { onlyIf { false } }")
        val config = File(dir, "test.properties")
        val settings = Properties().apply {
            setProperty("gradleHome", System.getProperty("mutakt.testGradleHome"))
            setProperty("gradleJava", java)
            setProperty("gradleUserHome", File(dir, "gradle-home").path)
            setProperty("projectDir", project.path)
            setProperty("testTask", ":test")
            setProperty("testWorkingDir", project.path)
            setProperty("testJava", java)
            setProperty("maxWorkers", "1")
            setProperty("offline", "true")
        }
        config.outputStream().use { settings.store(it, null) }
        val reason = File(dir, "not-judged.txt")
        val args = runnerArgs(dir, File(dir, "marker")) +
            listOf("--gradle-test-configuration", config.path, "--not-judged", reason.path)
        runCli(dir, args, expectedExit = 0, timeoutSeconds = 180)
        assertEquals("", File(dir, "report.tsv").readText())
        assertTrue("onlyIf condition is false, so 1 mutant is not judged" in reason.readText())
        assertFalse(File(dir, "marker").exists())
    }

    @Test
    fun `the runner and its test JVM end when Gradle is killed`(@TempDir dir: File) {
        val marker = File(dir, "marker")
        val hook = File(dir, "shutdown")
        val command = runnerCommand(listOf(hook.path) + runnerArgs(dir, marker), RunnerWithShutdownMarker::class.java.name)
        val daemonCommand = listOf(java, "-cp", classpath, FakeGradleDaemon::class.java.name) + command
        val gradle = ProcessBuilder(daemonCommand).redirectErrorStream(true).redirectOutput(Redirect.DISCARD).start()
        // 기준 실행 중에 Gradle을 끝냄. 기준 실행에는 시간 제한이 없어서 러너가 Gradle을 지켜보지 않으면 계속 기다림.
        val started = try {
            waitForMarker(marker)
            gradle.descendants().toList()
        } finally {
            gradle.destroyForcibly().waitFor()
        }

        runCatching { CompletableFuture.allOf(*started.map { it.onExit() }.toTypedArray()).get(120, TimeUnit.SECONDS) }
        val left = started.filter { it.isAlive }
        destroyAll(left)
        assertEquals(emptyList<ProcessHandle>(), left, "the runner or its test JVM kept running after Gradle ended")
        assertFalse(hook.exists(), "the abandoned runner started shutdown hooks")
        assertFalse(File(dir, "report.tsv").exists(), "the abandoned runner reported a verdict")
    }

    @Test
    fun `the end of a log too big for memory is still shown`(@TempDir dir: File) {
        val log = File(dir, "baseline.log")
        // 힙보다 긴 한 줄 뒤에 실패한 테스트가 남은 로그. 앞부분은 비워 둔 sparse 파일이라 디스크를 거의 차지하지 않음.
        Files.newByteChannel(log.toPath(), CREATE_NEW, WRITE, SPARSE).use {
            it.position(Runtime.getRuntime().maxMemory()).write(ByteBuffer.wrap("\nAgeTest > adult() FAILED\n".toByteArray()))
        }

        val tail = logTail(log, 40)

        // 힙보다 긴 줄도 버리지 않고 앞부분만 보여 줌.
        assertEquals("AgeTest > adult() FAILED", tail.last())
        assertTrue(tail.size == 2 && tail.first().length < 10_000 && tail.first().endsWith("... (line cut)"), "${tail.size}")
    }

    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `the tail stops at the start of the file with a CRLF split across read buffers`(@TempDir dir: File) {
        val log = File(dir, "split.log")
        val lines = List(64) { it.toString().padEnd(1023, '.') }
        // The final 65,536 bytes begin at the LF. The preceding CR belongs to the first line.
        log.writeText("first\r\n" + lines.joinToString("\n"))
        assertEquals(listOf("first") + lines, logTail(log, lines.size + 2))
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
        // 빈 줄이 있거나 줄바꿈으로 끝나지 않은 로그와 빈 로그도 `readLines`처럼 나눔.
        val other = File(dir, "other.log").apply { writeText("\n첫 줄\n\n마지막 줄") }
        assertEquals(listOf("", "첫 줄", "", "마지막 줄"), logTail(other, 40))
        assertEquals(emptyList<String>(), logTail(other.apply { writeText("") }, 40))
        assertEquals(emptyList<String>(), logTail(File(dir, "missing.log"), 40))
    }

    @Test
    fun `a line too long to show is cut, and the failing test's name before it still shows`(@TempDir dir: File) {
        // 큰 JSON을 비교하는 테스트처럼 실패 메시지가 1 MiB를 넘는 한 줄임. 한글은 UTF-8로 3바이트라 자르는 자리에서
        // 글자가 반으로 갈릴 수 있음.
        val message = "    => AssertionFailedError: expected: <${"가".repeat(200_000)}> but was: <${"나".repeat(200_000)}>"
        val log = File(dir, "baseline.log")
        log.writeText(
            listOf("Failures (1):", "  JUnit Jupiter:AgeTest:adult()", message, "       AgeTest.adult(AgeTest.kt:14)")
                .joinToString("\r\n", postfix = "\r\n"),
        )

        val tail = logTail(log, 40)

        assertEquals(listOf("Failures (1):", "  JUnit Jupiter:AgeTest:adult()"), tail.take(2))
        assertEquals("       AgeTest.adult(AgeTest.kt:14)", tail.last())
        // 반쪽 글자는 깨진 글자(�)로 남기지 않고 뺌.
        val cut = tail[2]
        assertTrue(cut.startsWith("    => AssertionFailedError: expected: <가가") && cut.length < 10_000, cut.take(100))
        assertTrue(cut.endsWith("가... (line cut)"), cut.takeLast(100))
    }

    @Test
    fun `lines the test JVM wrote in its default charset are read in that charset`(@TempDir dir: File) {
        // 표준 출력은 UTF-8임. JDK 17의 JUL·PrintWriter(System.out)과 charset을 정하지 않은 logback은 테스트 JVM의
        // 기본 인코딩으로 씀. 한국어 Windows에서 Gradle이 JDK 17로 돌면 MS949임.
        val ms949 = Charset.forName("x-windows-949")
        val log = File(dir, "baseline.log")
        log.writeBytes("표준 출력 한글 é 😀\r\n".toByteArray() + "경고: JUL 한글 줄\r\n".toByteArray(ms949))

        assertEquals(listOf("표준 출력 한글 é 😀", "경고: JUL 한글 줄"), logTail(log, 40, ms949))
    }

    @Test
    fun `UTF-8 output and native-encoded output on the same line both remain readable`(@TempDir dir: File) {
        val ms949 = Charset.forName("x-windows-949")
        val log = File(dir, "mixed.log")
        log.writeBytes("표준 출력 é 😀: ".toByteArray() + "경고: 한글".toByteArray(ms949) + " / 끝 😀\n".toByteArray())

        assertEquals(listOf("표준 출력 é 😀: 경고: 한글 / 끝 😀"), logTail(log, 40, ms949))
    }

    @Test
    fun `an invalid byte before a long line is cut does not hide the rest of its prefix`(@TempDir dir: File) {
        val log = File(dir, "invalid.log")
        log.writeBytes("Failure: ".toByteArray() + byteArrayOf(0xff.toByte()) + " diagnostic ".repeat(1000).toByteArray())

        val line = logTail(log, 1).single()

        assertTrue(line.startsWith("Failure: � diagnostic "), line.take(80))
        assertTrue(line.endsWith("... (line cut)"), line.takeLast(80))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `reading the last lines stops before the locked beginning of a log`(@TempDir dir: File) {
        val log = File(dir, "running.log")
        val tail = "\nfirst\nlast".toByteArray()
        RandomAccessFile(log, "rw").use { writer ->
            // Windows rejects reads in a region locked for writing, even from another handle in the same JVM.
            writer.setLength(128 * 1024L)
            writer.seek(writer.length() - tail.size)
            writer.write(tail)
            writer.channel.lock(0, 64 * 1024L, false).use {
                assertEquals(listOf("first", "last"), logTail(log, 2))
            }
        }
    }

    private fun runCli(dir: File, args: List<String>, expectedExit: Int, timeoutSeconds: Long = 30): String {
        val output = File(dir, "console")
        val runner = ProcessBuilder(runnerCommand(args))
            .redirectErrorStream(true).redirectOutput(output).start()
        try {
            assertTrue(runner.waitFor(timeoutSeconds, TimeUnit.SECONDS))
            val diagnostic = output.readText()
            assertEquals(expectedExit, runner.exitValue(), diagnostic)
            return diagnostic
        } finally { if (runner.isAlive) runner.destroyForcibly().waitFor() }
    }

    private fun runnerArgs(dir: File, marker: File): List<String> {
        // 변이체가 없으면 러너가 기준 실행 없이 끝남. 러너는 목록을 읽기만 해서 컴파일러 플러그인의 형식대로 직접 씀.
        val catalog = File(dir, "mutants.tsv")
            .apply { writeText("id\toperator\tfile\tline\tcolumn\n:#0\tNegateComparison\tA.kt\t1\t1\n") }
        val classpathFile = File(dir, "classpath.txt").apply { writeText(classpath.replace(File.pathSeparator, "\n")) }
        // 강제로 끝난 러너가 남기는 임시 디렉터리가 시스템 임시 디렉터리에 쌓이지 않게 [dir] 안에 둠.
        val jvmArgsFile = File(dir, "jvm-args.txt").apply {
            val args = listOfNotNull("-D$MARKER_PROPERTY=$marker", "-Djava.io.tmpdir=$dir", System.getProperty("mutakt.testCoverageAgent"))
            writeText(args.joinToString("\u0000"))
        }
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
