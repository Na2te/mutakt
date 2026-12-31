package dev.mutakt.runner

import dev.mutakt.jvm.CRASH_LOG_LIMIT
import dev.mutakt.jvm.clearCrashLogs
import dev.mutakt.jvm.crashLogDirectory
import dev.mutakt.jvm.isCrashLogDirectory
import dev.mutakt.runtime.MutantSwitch.MUTANT_ENV
import dev.mutakt.runtime.MutantSwitch.MUTANT_PROPERTY
import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import java.io.File
import java.io.IOException
import java.lang.ProcessBuilder.Redirect
import java.nio.charset.Charset
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.DosFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.streams.toList

/**
 * 테스트를 실행마다 새 JVM에서 돌림.
 *
 * static·`lazy` 값, JDBC 드라이버 등록, 시스템 프로퍼티처럼 JVM 하나에 남는 상태가 다음 실행에 이어지지 않음.
 * 끝나지 않는 변이체는 그 JVM만 끝내면 됨. 대신 실행마다 JVM을 띄우는 시간이 듦.
 *
 * [run]은 여러 스레드에서 동시에 불러도 됨. 동시에 도는 JVM마다 1부터 [maxParallelForks]까지의 번호를 하나씩
 * 줌. 결과 파일과 임시 디렉터리(`java.io.tmpdir`)는 실행마다 새 디렉터리에 둠. 프로젝트 디렉터리나 고정 포트처럼
 * 테스트가 직접 고른 자원은 나누지 못함.
 *
 * [run]은 테스트 JVM이 읽는 클래스가 이 객체를 만들 때와 달라졌으면 결과 대신 예외를 던짐([ClassFingerprint]).
 *
 * @param java 테스트를 돌릴 `java` 실행 파일.
 * @param classpath 대상 모듈·테스트·테스트 엔진과 러너(`TestRunMain`·JUnit Launcher).
 * @param jvmArgs 테스트 JVM에 그대로 넘길 인자. mutakt가 정하는 프로퍼티는 명령줄에서 이 뒤에 놓여 이 값보다 우선함.
 *   여기의 `java.io.tmpdir`은 실행마다 만드는 임시 디렉터리를 둘 곳으로 씀. OS 기본 문자셋으로 쓸 수 없는 경로면
 *   [workDir]에 둠.
 * @param testRunArgs 테스트 JVM의 진입점에 그대로 넘길 인자([TEST_SELECTION_OPTIONS]).
 * @param workDir 인자 파일·기준 실행 로그와 실행마다 만드는 디렉터리를 두는 곳. 이 객체를 만들 때 앞 러너가 남긴
 *   실행 디렉터리를 지워서, 두 객체가 함께 쓰면 안 됨.
 * @param rootDir 빌드의 루트 디렉터리. 이 안의 jar도 바뀌는지 지켜봄.
 * @param maxParallelForks 동시에 띄울 수 있는 테스트 JVM 수.
 * @param mainClass 테스트 JVM의 진입점. 테스트에서 가짜 진입점을 넣을 때만 바꿈.
 * @param copyRoot 클래스패스 복사본의 루트([ClasspathSnapshot.copyRoot]). 빌드 루트 밖이어도 이 아래의 jar가 바뀌는지 지켜봄.
 */
class ForkedTests(
    private val java: File,
    classpath: List<File>,
    jvmArgs: List<String> = emptyList(),
    private val testRunArgs: List<String> = emptyList(),
    private val workDir: File,
    rootDir: File,
    maxParallelForks: Int = 1,
    private val mainClass: String = "dev.mutakt.runner.TestRunMain",
    private val commandFactory: ((File, Path, Int, String, Boolean, Boolean) -> List<String>)? = null,
    /**
     * 참이면 테스트를 돌린 실행마다 그 테스트가 복사본 클래스패스로 돌았다는 기록([CLASSPATH_CHECK]이 `ok`)이 있어야 결과를
     * 받음. Gradle 실행 방식은 별도 빌드의 `Test` 태스크가 이 기록을 남김. 테스트 클래스가 없어 아무것도 돌지 않은 실행만
     * 기록 없이 받음.
     */
    private val requireClasspathCheck: Boolean = false,
    copyRoot: File? = null,
    /** 종료 직후 파일 핸들을 기다리는 최대 시간(밀리초). 테스트만 바꿈. */
    private val cleanupWaitMillis: Long = 1_000,
    /**
     * 제한 시간에 걸린 순간 결과 파일을 옮기는 중(`.part`만 있음)이던 실행에서 옮기기가 끝나기를 기다리는 최대 시간(밀리초).
     * 이 안에 끝나지 않으면 [RunResult.InvalidResult]임.
     */
    private val publicationWaitMillis: Long = 2_000,
    /** 판정을 멈추지 않고 알릴 경고를 받음. 여러 스레드에서 동시에 불릴 수 있음. */
    private val warn: (String) -> Unit = System.err::println,
) {
    /**
     * [result]를 받아도 되는지 실행 디렉터리 [runDir]의 기록으로 확인함. 기록이 `ok`가 아니거나, 판정을 내는 결과(끝남·
     * 비정상 종료·시간 초과)인데 기록이 없으면 판정을 멈춤. 별도 빌드가 복사본 대신 원본을 읽었거나, 읽은 클래스패스를
     * 알 수 없는 실행의 결과는 얼린 클래스의 판정이 아님.
     */
    private fun checkedClasspath(runDir: Path, result: RunResult): RunResult {
        val record = runDir.resolve(CLASSPATH_CHECK).toFile().takeIf { it.exists() }?.readText()
        check(record == null || record == "ok") {
            "mutakt: the test task did not run on the classpath copy mutakt gave it ($record). A doFirst action or plugin " +
                "of the test task may set its classpath or testClassesDirs; mutate cannot judge mutants on classes " +
                "another build may change."
        }
        // 시간 초과인데 기록이 없으면 테스트가 시작하기 전(별도 빌드의 설정 단계 등)에 끝난 것이라 어떤 클래스도 읽지 않음.
        // 판정이 아니므로 받아서 원래대로 제한 시간을 늘려 다시 돌게 함.
        // 결과 없이 끝났는데 기록이 없으면 별도 빌드가 테스트를 시작하기 전에 실패한 것임(잠금 대기·메모리 부족·준비
        // 태스크 실패 등). 그 실행만 `Crashed`로 둠. 기준 실행이면 MutationRunner가 멈추고, 변이체면 `CRASHED`라 점수를 내지 않음.
        if (requireClasspathCheck && record == null && result is RunResult.Crashed) return result.copy(beforeTests = true)
        check(!requireClasspathCheck || record != null || result == RunResult.NoTestClasses || result == RunResult.TestTaskSkipped || result == RunResult.TimedOut ||
            result == RunResult.TimedOutBeforeTests || result is RunResult.StoppedByGradle || result is RunResult.InvalidResult) {
            "mutakt: the test task ended ($result) without reporting that its tests ran on the classpath copy mutakt gave " +
                "it, so the result is not a verdict on that copy. Check the run's output for an error before the tests started."
        }
        return result
    }

    private val classes = ClassFingerprint(classpath, rootDir, copyRoot)

    /**
     * 테스트 JVM이 받는 [jvmArgs]에서 `@` 인자 파일(`jvmArgs("@jvm.args")`)을 펼친 목록. 테스트 JVM은 러너의 작업 디렉터리
     * (`test` 태스크의 `workingDir`)에서 떠서 상대 경로도 그 기준임.
     */
    private val expandedJvmArgs = expandJavaArgumentFiles(jvmArgs, File("").absoluteFile)

    // 클래스패스와 JVM 인자는 인자 파일로 넘김. 명령줄로 넘기면 Windows의 명령줄 길이 제한에 걸릴 수 있음.
    private val classpathAndJvmArgs = writeArgFiles(listOf("-cp", classpath.joinToString(File.pathSeparator)) + jvmArgs, workDir)
    private val freeWorkers = LinkedBlockingQueue((1..maxParallelForks).toList())
    private val interruptedTests = ConcurrentHashMap<String, List<String>>()
    private val crashLogs = ConcurrentHashMap<String, String>()
    private var crashLimitWarned = false
    private val attempts = ConcurrentHashMap<String, Int>()
    private val controlAttempts = ConcurrentHashMap<String, Int>()
    private val failureLog = FailureLog()
    internal fun writeFailureLog(file: File, checksum: File? = null) = failureLog.write(file, checksum)

    /** 별도 빌드가 `test` 태스크의 `timeout`을 지우지 못했다고 이미 알렸는지. 실행마다 같은 이유라 한 번만 알림. */
    private val timeoutNotClearedWarned = AtomicBoolean(false)

    /** 실패 요약 없이 끝난 실행에서 마지막 체크포인트에 실행 중이던 테스트. 직접 원인이라는 뜻은 아님. */
    fun testsRunningWhenInterrupted(mutant: String): List<String> =
        interruptedTests[mutant].orEmpty() + listOfNotNull(crashLogs[mutant]?.let { "diagnostic log (last 64 KiB): $it" })

    // 실행마다 만드는 임시 디렉터리를 둘 곳. `test` 태스크의 JVM이 임시 파일을 두는 곳과 같음. JVM 인자의
    // `java.io.tmpdir`이 가리키는 디렉터리(아직 없으면 만듦)이고, 그 인자가 없으면 시스템 임시 디렉터리임. `@` 인자
    // 파일 안의 값도 `java`처럼 펼친 순서대로 보고 마지막 값을 씀([expandedJvmArgs]). 러너는 `test` 태스크의 JDK와
    // 환경 변수로 떠서 시스템 임시 디렉터리가 같음. 프로젝트 안에는 두지 않음. 경로가 길어져
    // 유닉스 도메인 소켓을 만들지 못하고, Git처럼 상위 디렉터리로 올라가며 찾는 도구가 사용자 프로젝트를 찾음.
    private val tmpBase: Path = Path.of(
        expandedJvmArgs.lastOrNull { it.startsWith("-Djava.io.tmpdir=") }?.substringAfter('=')
            ?: System.getProperty("java.io.tmpdir"),
    ).toAbsolutePath().let { base ->
        // 여기 만드는 디렉터리의 경로는 테스트 JVM의 명령줄로 넘어감. 명령줄은 OS 기본 문자셋(Windows는 코드 페이지)을
        // 거쳐 거기 없는 글자가 `?`가 됨. 그러면 임시 파일을 만드는 테스트와 JUnit 6의 Launcher가 실패해서, 그럴 때만
        // 작업 디렉터리에 둠. 명령줄로 넘기는 인자 파일도 거기 있어서, 테스트 JVM이 뜨는 한 그 문자셋으로 쓸 수 있음.
        if (nativeCharset.newEncoder().canEncode(base.toString())) base else workDir.toPath().toAbsolutePath()
    }.also {
        // 없을 때만 만듦. JDK 11의 createDirectories는 디렉터리를 가리키는 심볼릭 링크(macOS의 /tmp 등)에도 예외를 던짐.
        if (!Files.isDirectory(it)) Files.createDirectories(it)
    }

    private val tmpDirs = RunTempDirectories(tmpBase, cleanupWaitMillis)

    init {
        clearCrashLogs(workDir)
        // 강제로 끝난 러너는 실행 디렉터리와 임시 디렉터리를 지우지 못함. 다음 실행에 보이지는 않지만 쌓이지 않게 지움.
        // 임시 디렉터리의 기록은 그 옆에 있어 `clean`으로 실행 디렉터리가 사라진 뒤에도 찾음.
        // 이전 버전은 임시 디렉터리의 경로를 실행 디렉터리의 [LEGACY_TMP_DIR_RECORD]에 적었음. 그 경로는 같은 디렉터리인지
        // 확인할 수 없어 따라 지우지 않고, 사용자가 직접 지울 수 있게 기록과 실행 디렉터리를 그대로 둠.
        val (legacy, leftover) = workDir.listFiles().orEmpty().filter { it.name.startsWith("run-") }
            .partition { File(it, LEGACY_TMP_DIR_RECORD).isFile }
        leftover.forEach { RunTempDirectories.deleteUntil(it.toPath(), RunTempDirectories.deadlineAfter(cleanupWaitMillis)) }
        if (legacy.isNotEmpty()) {
            System.err.println(
                "mutakt: ${legacy.size} run folder(s) from an older mutakt version name temp folders it no longer deletes; " +
                    "delete the folder named in each $LEGACY_TMP_DIR_RECORD and then the run folder: " +
                    legacy.joinToString { it.path },
            )
        }
        if (!tmpDirs.tracked) {
            System.err.println(
                "mutakt: cannot record run temp folders in $tmpBase; a cancelled run may leave its temp folder there",
            )
        }
        tmpDirs.reclaimAbandoned()
    }

    /**
     * 기준 실행의 출력. 기준 실행이 실패했을 때 원인을 볼 수 있게 남김.
     *
     * 표준 출력·오류는 UTF-8임. 기본 인코딩으로 쓰는 출력(charset을 정하지 않은 logback, JDK 17의
     * `PrintWriter(System.out)`·JUL 등)은 `test` 태스크의 `file.encoding`을 따름. 그 값이 UTF-8이 아니면(한국어
     * Windows에서 Gradle이 JDK 17로 돌 때 등) 한 줄에도 두 인코딩이 섞임. 러너는 UTF-8로 읽을 수 없는 부분을
     * [testCharset]으로 읽어 보여 줌.
     */
    val baselineLog = File(workDir, "baseline.log")

    /**
     * 테스트 JVM의 기본 인코딩. Gradle이 `test` 태스크의 JVM 인자에 늘 넣는 `-Dfile.encoding`의 값(인자 파일 안의 값
     * 포함)임. 이 JDK에 없는 이름이면 테스트 JVM처럼 UTF-8로 보고, 값이 없어도 UTF-8로 봄.
     */
    val testCharset: Charset = expandedJvmArgs.lastOrNull { it.startsWith("-Dfile.encoding=") }
        ?.let { runCatching { Charset.forName(it.substringAfter('=')) }.getOrNull() }
        ?: Charsets.UTF_8

    fun run(mutant: String, timeoutMillis: Long?): RunResult = execute(mutant, timeoutMillis, null)

    internal fun runControl(verifiedMutant: String, timeoutMillis: Long): RunResult =
        execute(NO_MUTANT, timeoutMillis, verifiedMutant)

    private fun execute(mutant: String, timeoutMillis: Long?, controlFor: String?): RunResult {
        val worker = freeWorkers.take()
        try {
            return runAs(worker, mutant, timeoutMillis, controlFor).also { classes.checkUnchanged() }
        } finally {
            freeWorkers.put(worker)
        }
    }

    private fun runAs(worker: Int, mutant: String, timeoutMillis: Long?, controlFor: String?): RunResult {
        // 결과 파일을 둘 디렉터리와 임시 디렉터리 모두 이번에 새로 만든 것만 씀. 이름이 같은 디렉터리가 이미 있으면
        // 다른 이름으로 만듦. 그래서 중단된 러너가 남긴 파일을 지우지 못했어도 이번 실행에는 보이지 않음.
        val runDir = Files.createTempDirectory(workDir.toPath(), "run-")
        val attempt = when {
            controlFor != null -> controlAttempts.merge(controlFor, 1, Int::plus)!!
            mutant != NO_MUTANT -> attempts.merge(mutant, 1, Int::plus)!!
            else -> 0
        }
        var tmpDir: Path? = null
        try {
            // 러너가 강제로 끝나 finally가 돌지 못하면 다음 러너가 기록을 보고 임시 디렉터리를 지움.
            tmpDir = tmpDirs.create()
            return runIn(runDir, tmpDir, worker, mutant, timeoutMillis, controlFor != null).also { result ->
                if (attempt > 0 && result is RunResult.Finished && result.failed > 0) {
                    failureLog.record(controlFor ?: mutant, attempt, result.failedTests, runDir.toFile(), control = controlFor != null)
                }
                val running = runDir.resolve("running-tests.txt").toFile()
                interruptedTests[mutant] = if (result is RunResult.Finished || !running.exists()) emptyList()
                else running.readLines().filter { it.isNotBlank() }.map { "running at last checkpoint: ${unescapeField(it)}" }
                if (result is RunResult.Crashed && result.beforeTests && mutant != NO_MUTANT) {
                    // 변이체 실행의 출력은 baseline.log가 아니라 실행마다 남기는 진단 로그에 있음.
                    warn(
                        "mutakt: the nested Gradle build of mutant $mutant ended (exit code ${result.exitCode}) before the " +
                            "test task started its tests, so the run is CRASHED and the score is unavailable. " +
                            "Its output: ${crashLogs[mutant] ?: "not retained"}",
                    )
                }
            }
        } finally {
            warnIfTimeoutNotCleared(runDir)
            val deadline = RunTempDirectories.deadlineAfter(cleanupWaitMillis)
            tmpDir?.let { tmpDirs.release(it, deadline) }
            RunTempDirectories.deleteUntil(runDir, deadline)
        }
    }

    /**
     * init script가 `test` 태스크의 `timeout`을 지우지 못하고 남긴 기록(이미 확정된 프로퍼티 등)을 실행 디렉터리를 지우기 전에
     * 읽어 이 객체에서 한 번만 알림. 판정은 바꾸지 않음. 그 `timeout`에 걸린 실행은 [RunResult.StoppedByGradle]이라 판정 근거가 아님.
     */
    private fun warnIfTimeoutNotCleared(runDir: Path) {
        val record = runDir.resolve(TIMEOUT_NOT_CLEARED).toFile()
        if (!record.isFile || !timeoutNotClearedWarned.compareAndSet(false, true)) return
        val reason = runCatching { record.readText().trim() }.getOrNull().orEmpty().ifEmpty { "no reason recorded" }
        warn(
            "mutakt: the nested Gradle build could not remove the timeout of the test task ($reason), so runs after the " +
                "first run without mutants can still be stopped by Gradle at that timeout; such runs are never verdicts. " +
                "Do not finalize the timeout property so that mutakt's own limits bound those runs.",
        )
    }

    /** init script가 남긴 [GRADLE_STOP] 기록. 없거나 알 수 없는 값이면 null이라 호출한 쪽이 `Crashed`로 둠. */
    private fun readGradleStop(runDir: Path): RunResult.StoppedByGradle? {
        val record = runDir.resolve(GRADLE_STOP).toFile().takeIf { it.isFile }?.readText()?.trim() ?: return null
        return when {
            record == "lock-timeout" -> RunResult.StoppedByGradle(GradleStop.LOCK_TIMEOUT, null)
            record.startsWith("task-timeout	") ->
                RunResult.StoppedByGradle(GradleStop.TASK_TIMEOUT, record.substringAfter('	').toLongOrNull())
            else -> null
        }
    }

    private fun runIn(runDir: Path, tmpDir: Path, worker: Int, mutant: String, timeoutMillis: Long?, control: Boolean): RunResult {
        val result = runDir.resolve("result.txt").toFile()
        val runId = mutationRunId(runDir)
        val command =
            listOf(java.path) + classpathAndJvmArgs + listOf(
                "-D$MUTANT_PROPERTY=$mutant",
                // 동시에 도는 JVM끼리 겹치지 않는 번호. Gradle의 test 태스크도 org.gradle.test.worker를 줘서, 이 번호로
                // 포트나 경로를 나누는 테스트는 그대로 돎.
                "-Dmutakt.worker=$worker", "-Dorg.gradle.test.worker=$worker",
                "-Dmutakt.runId=$runId",
                "-Djava.io.tmpdir=$tmpDir${File.separator}",
                // 표준 출력·오류를 UTF-8로 씀. 러너가 기준 실행 로그를 UTF-8로 읽음. 정하지 않으면 파일로 돌린 출력의
                // 인코딩이 JDK마다 다름. JDK 19부터는 플랫폼 인코딩(한국어 Windows는 MS949)이라 거기 없는 글자가 `?`가 됨.
                // JDK 17·18은 `sun.`이 붙은 이름을 읽음. 테스트가 보는 `file.encoding`은 `test` 태스크 값 그대로 둠.
                // 바꾸면 기본 인코딩을 쓰는 테스트가 `test`와 다르게 돎. 그래서 기본 인코딩으로 쓰는 출력은 그 값을
                // 따름([baselineLog]).
                "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                "-Dsun.stdout.encoding=UTF-8", "-Dsun.stderr.encoding=UTF-8",
                mainClass, "--result", result.path,
            ) + testRunArgs + if (control) listOf("--verification-control", "true") else emptyList()
            // 테스트가 띄운 하위 프로세스는 시스템 프로퍼티를 물려받지 못해 환경 변수로도 넘김. 기준 실행에도 빈 값을 넣어
            // 러너가 물려받은 번호로 변이체가 켜지지 않게 함.
        val selectedCommand = commandFactory?.invoke(result, tmpDir, worker, mutant, timeoutMillis != null, control) ?: command
        synchronized(crashLogs) { crashLogs.remove(mutant)?.let { Files.deleteIfExists(Path.of(it)) } }
        val tree = ProcessTree.start(java, selectedCommand, runDir,
            if (mutant == NO_MUTANT) Redirect.to(baselineLog) else Redirect.PIPE,
            mapOf(MUTANT_ENV to mutant, "MUTAKT_RUN_ID" to runId))
        val process = tree.process
        val output = if (mutant == NO_MUTANT) null else DiagnosticTail(process.inputStream)
        var crashed = false
        try {
            val finished = when (timeoutMillis) {
                null -> process.waitFor().let { true }
                else -> process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
            }
            // A publisher may finish its atomic rename while this process is checking the deadline.
            val partial = File(result.path + ".part")
            val publishing = partial.exists()
            if (result.exists()) return checkedClasspath(runDir, readTestResult(result))
            if (publishing) {
                // 제한 시간에 걸린 순간 결과를 다 쓰고 옮기던 중일 수 있음. 아직 도는 실행이면 옮기기를 잠깐 기다림.
                // 옮겨진 결과도 형식이 틀리면 readTestResult가 InvalidResult로 둠.
                if (!finished && awaitPublication(result, partial, process)) return checkedClasspath(runDir, readTestResult(result))
                return RunResult.InvalidResult("test result publication did not finish")
            }
            readGradleStop(runDir)?.let { return checkedClasspath(runDir, it) }
            if (!finished) {
                // Gradle 실행은 Test 태스크가 시작될 때 기록을 남김. 기록이 없으면 변이 코드가 돌지 않았음.
                val started = !requireClasspathCheck || runDir.resolve(CLASSPATH_CHECK).toFile().exists()
                return checkedClasspath(runDir, if (started) RunResult.TimedOut else RunResult.TimedOutBeforeTests)
            }
            crashed = true
            return checkedClasspath(runDir, RunResult.Crashed(
                runDir.resolve("exit-code.txt").toFile().takeIf { it.exists() }?.readText()?.toInt() ?: process.exitValue(),
            ))
        } finally {
            // 시간 초과이거나 기다리던 스레드가 중단돼 나온 경우에도 테스트 JVM과 그 하위 프로세스를 남기지 않음.
            // 테스트 JVM이 이미 끝나도 OS 그룹에는 그 자식들이 남아 있어 함께 끝낼 수 있음.
            try {
                tree.close()
            } finally {
                output?.close()
                if (crashed && output != null) {
                    try {
                        retainCrash(mutant, output.bytes())
                    } catch (e: IOException) {
                        warn("mutakt: could not retain crash output for $mutant: ${e.message}")
                    }
                }
            }
        }
    }

    private fun retainCrash(mutant: String, tail: ByteArray) = synchronized(crashLogs) {
        if (crashLogs.size >= CRASH_LOG_LIMIT) {
            if (!crashLimitWarned) warn("mutakt: retained $CRASH_LOG_LIMIT crash logs; further crash output is omitted")
            crashLimitWarned = true
            return@synchronized
        }
        val dir = crashLogDirectory(workDir)
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(dir)
        if (!isCrashLogDirectory(dir)) {
            warn("mutakt: cannot retain crash output in $dir because it is not a local directory")
            return@synchronized
        }
        // A restored or old report must never point to new output with different contents.
        val hash = MessageDigest.getInstance("SHA-256")
        hash.update(mutant.toByteArray())
        hash.update(0.toByte())
        val name = hash.digest(tail).joinToString("") { "%02x".format(it) }
        val path = dir.resolve("$name.log")
        Files.newOutputStream(path, CREATE_NEW).use { it.write(tail) }
        crashLogs[mutant] = path.toAbsolutePath().toString()
    }

    /**
     * [partial]을 [result]로 옮기기가 끝나기를 [publicationWaitMillis]까지 기다림. 옮겨졌으면 참. [partial]이 사라지거나
     * 실행이 끝나면 더 기다리지 않음.
     */
    private fun awaitPublication(result: File, partial: File, process: Process): Boolean {
        val deadline = RunTempDirectories.deadlineAfter(publicationWaitMillis)
        while (!result.exists() && partial.exists() && process.isAlive &&
            !RunTempDirectories.deadlineReached(System.nanoTime(), deadline)
        ) Thread.sleep(10)
        return result.exists()
    }
}

/** 별도 빌드가 `test` 태스크의 `timeout`을 지우지 못했을 때 init script가 실행 디렉터리에 그 이유를 적는 파일. */
internal const val TIMEOUT_NOT_CLEARED = "timeout-not-cleared.txt"

/** [processes]를 강제로 끝내고, 포트나 파일을 놓을 때까지 잠시 기다림. */
internal fun destroyAll(processes: List<ProcessHandle>) {
    processes.forEach { it.destroyForcibly() }
    processes.forEach { process -> runCatching { process.onExit().get(5, TimeUnit.SECONDS) } }
}

/**
 * OS의 기본 문자셋. 인자 파일을 쓸 때 씀. 기준 실행 로그를 읽을 때는 쓰지 않음([ForkedTests.baselineLog]).
 *
 * `native.encoding`은 JDK 17에 생긴 프로퍼티라, 러너가 JDK 11~16에서 돌면 없음. 그때는 OS가 파일 이름·명령줄에 쓰는
 * `sun.jnu.encoding`을 씀.
 */
internal val nativeCharset: Charset =
    Charset.forName(System.getProperty("native.encoding") ?: System.getProperty("sun.jnu.encoding"))

/**
 * [args]를 [dir]의 인자 파일에 적고, `java` 명령줄에서 그 파일들을 가리키는 인자를 돌려줌.
 *
 * `java`는 명령줄의 `@파일`만 펼침. 인자 파일 안의 `@파일`은 진입점 클래스 이름으로 읽어 테스트 JVM이 뜨지 못함.
 * 그래서 `@`로 시작하는 인자는 `test` 태스크에서처럼 명령줄의 같은 자리에 두고, 그 앞뒤 인자를 서로 다른 인자
 * 파일에 적음. 순서가 그대로라 같은 프로퍼티는 뒤에 준 값이 이김.
 *
 * `java`는 인자 파일을 플랫폼 기본 인코딩으로 읽어서, 한글 경로가 깨지지 않게 같은 인코딩으로 씀.
 */
internal fun writeArgFiles(args: List<String>, dir: File): List<String> {
    val commandLine = mutableListOf<String>()
    val part = mutableListOf<String>()
    var files = 0
    fun writePart() {
        val file = File(dir, "java-${files++}.args")
        file.writeText(part.joinToString("\n", transform = ::quoted), nativeCharset)
        commandLine += "@${launcherPath(file)}"
        part.clear()
    }
    for (arg in args) {
        if (arg.startsWith("@")) {
            writePart()
            commandLine += arg
        } else {
            part += arg
        }
    }
    writePart()
    return commandLine
}

/**
 * `java`가 [file]을 인자 파일로 열 수 있는 경로.
 *
 * `java`는 JVM을 띄우기 전에 인자 파일을 C 런타임으로 열어서, Windows에서는 MAX_PATH(260자) 이상인 경로를 열지
 * 못함. 그런 경로는 길이 제한이 없는 `\\?\` 형식으로 바꿈. 이 형식은 `.`·`..`를 풀지 않아 먼저 절대 경로로 정리함.
 */
internal fun launcherPath(file: File): String {
    val path = file.toPath().toAbsolutePath().normalize().toString()
    return when {
        !System.getProperty("os.name").startsWith("Windows") || path.length < 260 -> path
        // 네트워크 공유 폴더(`\\서버\공유`)는 `\\?\UNC\서버\공유` 형식을 씀.
        path.startsWith("""\\""") -> """\\?\UNC\""" + path.removePrefix("""\\""")
        else -> """\\?\""" + path
    }
}

/**
 * 변이체 실행의 출력을 버리는 곳.
 *
 * Windows의 `Redirect.DISCARD`는 상대 경로 `NUL`임. JDK는 작업 디렉터리와 합친 길이가 긴 상대 경로를 `\\?\`
 * 형식으로 바꿔 엶. `NUL`은 이 형식에서 장치가 아닌 네트워크 경로가 됨. 그래서 러너의 작업 디렉터리(`test` 태스크의
 * `workingDir`)가 244자 이상이면 테스트 JVM이 뜨지 못함. 장치 경로 `\\.\NUL`은 작업 디렉터리와 상관없이 열림.
 */
private val discardOutput: Redirect =
    if (System.getProperty("os.name").startsWith("Windows")) Redirect.to(File("""\\.\NUL""")) else Redirect.DISCARD

/** 인자 파일에 쓸 따옴표 문자열로 바꿈. 따옴표 안에서는 역슬래시가 이스케이프 문자임. */
private fun quoted(arg: String): String =
    "\"" + arg.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r") + "\""

/** 이전 버전이 실행 디렉터리에 그 실행의 임시 디렉터리 경로를 적던 파일. 지금은 읽기만 하고 따르지 않음. */
private const val LEGACY_TMP_DIR_RECORD = "tmpdir.txt"

/** Stable across command construction for this attempt, distinct from every other run directory. */
internal fun mutationRunId(runDir: Path): String =
    UUID.nameUUIDFromBytes(runDir.toAbsolutePath().toString().toByteArray(Charsets.UTF_8)).toString()

/**
 * [path]와 그 안을 지움. 링크(심볼릭 링크·Windows junction)는 따라 들어가지 않고 링크 자체만 지움. 다른 프로세스가
 * 연 파일처럼 지우지 못한 것은 남겨 둠.
 *
 * Windows는 읽기 전용 속성이 붙은 것을 지우지 않음(Git이 객체 파일을 이렇게 만듦). 속성은 이름이 아니라 파일에
 * 붙어서, 테스트가 바깥 파일에 건 하드 링크(로컬 `git clone`의 객체 파일 등)에서 풀면 바깥 파일의 속성도 바뀜. 그래서
 * 속성은 그대로 두고 이름만 지움([WindowsFiles.deleteIgnoringReadOnly]). 그 삭제를 지원하지 않는 Windows·파일
 * 시스템에서만 디렉터리와 하드 링크가 하나뿐인 파일의 속성을 풀고 지움. 링크 수를 읽지 못한 파일은 남겨 둠.
 *
 * `File.deleteRecursively`는 링크를 따라 들어가서, 테스트가 임시 디렉터리에 남긴 링크가 가리키는 바깥 파일까지 지움.
 */
internal fun deleteWithoutFollowingLinks(
    path: Path,
    deleteIgnoringReadOnly: (Path) -> Boolean = WindowsFiles::deleteIgnoringReadOnly,
) {
    val attributes = runCatching {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    }.getOrNull() ?: return
    // JDK는 Windows junction을 심볼릭 링크가 아니라 디렉터리이면서 isOther(재분석 지점)인 것으로 봄.
    val isLink = attributes.isSymbolicLink || attributes.isOther
    if (attributes.isDirectory && !isLink) {
        // 디렉터리는 하드 링크가 될 수 없음. 테스트가 읽기 전용으로 바꿨더라도 안의 파일을 정리할 수 있게 함.
        if ("posix" in path.fileSystem.supportedFileAttributeViews()) {
            runCatching {
                val permissions = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)
                Files.setPosixFilePermissions(path, permissions + setOf(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE,
                ))
            }
        }
        runCatching { Files.newDirectoryStream(path).use { it.toList() } }.getOrDefault(emptyList())
            .forEach { deleteWithoutFollowingLinks(it, deleteIgnoringReadOnly) }
    }
    val deleted = runCatching { Files.delete(path) }
    if (deleted.exceptionOrNull() !is AccessDeniedException || !WindowsFiles.available) return
    if (deleteIgnoringReadOnly(path)) return
    deleteUnsharedReadOnlyEntry(path, attributes)
}

/** Fallback on Windows file systems without FILE_DISPOSITION_FLAG_IGNORE_READONLY_ATTRIBUTE. */
internal fun deleteUnsharedReadOnlyEntry(path: Path, attributes: BasicFileAttributes) {
    // 링크의 속성은 건드리지 않음. 파일은 하드 링크가 하나뿐임을 확인했을 때만 속성을 풂.
    if (attributes.isSymbolicLink || attributes.isOther) return
    if (!attributes.isDirectory && WindowsFiles.linkCount(path) != 1) return
    runCatching {
        val dos = Files.getFileAttributeView(path, DosFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS) ?: return
        dos.setReadOnly(false)
        Files.delete(path)
    }
}
