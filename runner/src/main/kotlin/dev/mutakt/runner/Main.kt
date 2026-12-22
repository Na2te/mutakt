package dev.mutakt.runner

import dev.mutakt.jvm.crashLogCollision
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.PrintStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import kotlin.math.ceil
import kotlin.system.exitProcess

/**
 * 러너 진입점. Gradle의 `mutate` 태스크가 별도 JVM으로 띄우고, 이 JVM이 테스트 JVM을 실행마다 새로 띄움.
 *
 * 인자는 `--catalog <목록 파일> --report <결과 파일>
 * --classpath-file <파일> --jvm-args-file <파일> --java <java 실행 파일> --work-dir <작업 디렉터리>
 * --root-dir <빌드 루트 디렉터리> [--max-parallel-forks <수>] [--test-timeout-millis <밀리초>
 * --test-max-parallel-forks <수> --test-filter-timeout-multiplier <배수>] [--not-judged <미판정 이유 파일>]
 * [--timeout-floor-millis <밀리초>] [--lock-file <잠금 파일> --task-lock-file <잠금 파일> --task-lock-token <값>]
 * [--gradle-user-home <디렉터리>] [--snapshot-max-bytes <바이트>] [--snapshot-max-files <수>]`와
 * [TEST_SELECTION_OPTIONS]임. 클래스패스 파일에는 테스트 JVM의 클래스패스를 한 줄에
 * 하나씩, JVM 인자 파일에는 테스트 JVM의 인자를 NUL로 구분해 적음. 동시 실행 수는 주지 않으면 1임. `test` 태스크의 시간
 * 제한을 주지 않으면 기준 실행에 제한이 없음.
 */
fun main(args: Array<String>) {
    // Gradle 데몬이 러너를 끝내지 못하고 사라지면(강제 종료·충돌) 러너도 끝냄. 아니면 주인 없는 러너가 남은 변이체를
    // 계속 돌리며 다음 `mutate`의 결과 파일에 판정을 덧붙임. 기준 실행 중에 사라지는 경우까지 잡으려고 맨 먼저 둠.
    ProcessHandle.current().parent().ifPresent { gradle ->
        gradle.onExit().thenRun {
            // 테스트 JVM도 러너를 지켜보지만 막 뜨는 JVM은 아직 지켜보기 전이라 직접 끝냄. 끝나기를 기다리지는 않음.
            // 기다리는 동안 실행 스레드가 결과 없이 끝난 테스트 JVM을 보고 새 JVM을 띄울 수 있음.
            ProcessHandle.current().descendants().forEach { it.destroyForcibly() }
            Runtime.getRuntime().halt(1)
        }
    }
    // 표준 오류를 Gradle이 읽는 인코딩으로 씀. Gradle은 러너의 출력을 자기 기본 인코딩으로 읽고 그 인코딩을
    // `-Dfile.encoding`으로 넘김. System.err는 JDK 19부터 플랫폼 인코딩(한국어 Windows는 MS949)으로 씀. Gradle이
    // UTF-8로 돌면 한글이 되살릴 수 없게 깨짐.
    System.setErr(PrintStream(FileOutputStream(FileDescriptor.err), true, Charset.defaultCharset()))
    val options = args.toList().chunked(2).associate { (name, value) -> name to value }
    val workDir = File(options.getValue("--work-dir"))
    // 다른 러너가 같은 작업 디렉터리를 쓰고 있으면 그 실행 디렉터리와 인자 파일을 지우기 전에 멈춤([WorkDirLock]).
    // 작업 디렉터리에 무엇이든 쓰기 전에 잡고, 프로세스가 끝날 때까지 쥠. 작업 디렉터리의 잠금은 늘 잡아 직접 띄운 러너와
    // `mutate`가 띄운 러너도 서로 막음.
    // - `mutate`가 띄운 러너는 `mutate`가 준 러너 잠금(`--lock-file`)을 더 잡음. 태스크 잠금은 부모 태스크가 쥐고 있음.
    // - 직접 띄운 러너는 `mutate`가 쓰는 태스크 잠금([MutateLockPaths])을 잡아, `mutate`가 결과 파일을 지우고 인자 파일을
    //   쓰는 동안에는 시작하지 않고, 이 러너가 도는 동안에는 `mutate`가 시작하지 않음.
    val managedLock = options["--lock-file"]?.let(::File)
    // 태스크 잠금(또는 받은 러너 잠금)을 먼저 잡아, 태스크와 직접 띄운 러너가 맞붙어도 한쪽은 늘 시작함.
    val lockFiles = listOf(managedLock ?: MutateLockPaths(File(options.getValue("--root-dir")), workDir).task) +
        File(workDir, WorkDirLock.FILE_NAME)
    workDirLocks = lockFiles.distinctBy { it.canonicalFile }.map { lockFile ->
        WorkDirLock.acquire(lockFile) ?: run {
            System.err.println(
                "mutakt: another mutation run is using $workDir (lock $lockFile); wait for it to finish. " +
                    "Its working files were not changed.",
            )
            exitProcess(EXIT_WORK_DIR_BUSY)
        }
    }
    // POSIX에서는 쥔 잠금 파일이 지워지거나 바뀔 수 있어 지켜봄([LockWatch]). `mutate`가 띄운 러너는 태스크 잠금을 쥐지
    // 않지만, 태스크는 띄운 러너를 멈출 수 없어 러너가 그 잠금도 봄. 태스크가 잠근 뒤 적은 값(`--task-lock-token`)이 그 이름의
    // 파일에 그대로인지 확인함. 러너가 뜨기 전에 잃었으면 작업 디렉터리를 건드리기 전에 멈춤.
    val taskLock = options["--task-lock-file"]?.let(::File)?.let { file ->
        val token = options.getValue("--task-lock-token")
        file to { WorkDirLock.stillHeldElsewhere(file, token) }
    }
    val watched: List<Pair<File, () -> Boolean>> = workDirLocks.map { it.file to it::stillHeld } + listOfNotNull(taskLock)
    val lockWatch = LockWatch(watched, workDir)
    lockWatch.check()
    lockWatch.start()
    // Windows의 System.load도 native encoding을 거침. 테스트의 TMP/TEMP를 상속한 러너가 그 경로에
    // JNA DLL을 풀면 Job Object를 만들기 전에 실패함. 테스트 환경은 그대로 두고 러너의 추출 위치만 바꿈.
    if (System.getProperty("os.name").startsWith("Windows") && System.getProperty("jna.tmpdir") == null &&
        !nativeCharset.newEncoder().canEncode(System.getProperty("java.io.tmpdir"))) {
        System.setProperty("jna.tmpdir", workDir.absolutePath)
    }
    val logCharset = options["--log-charset"]?.takeUnless { it == "auto" }?.let(Charset::forName)
    require(logCharset == null || "\n".toByteArray(logCharset).contentEquals(byteArrayOf(10))) {
        "mutakt: logCharset must use ASCII-compatible line breaks (for example UTF-8, MS949 or windows-1252)"
    }
    val maxParallelForks = options["--max-parallel-forks"]?.toInt() ?: 1
    val gradle = options["--gradle-test-configuration"]?.let { GradleTestCommand(File(it)) }
    val classpath = File(options.getValue("--classpath-file")).readLines().filter { it.isNotBlank() }.map(::File)
    val jvmArgs = File(options.getValue("--jvm-args-file")).readText().split('\u0000').filter { it.isNotEmpty() }
    val runFiles = listOf("--catalog", "--report", "--not-judged", "--failure-log", "--failure-log-checksum", "--classpath-file", "--jvm-args-file",
        "--test-class-names-file", "--gradle-test-configuration", "--lock-file", "--task-lock-file").mapNotNull { options[it]?.let(::File) }
    val collision = crashLogCollision(workDir, runFiles + classpath + gradle?.snapshotInputs.orEmpty() + javaAgentJars(jvmArgs) + gradle?.javaAgents.orEmpty())
    if (collision != null) {
        System.err.println("mutakt: mutation inputs and outputs must use files outside the crash log directory: $collision")
        exitProcess(1)
    }
    for (log in listOfNotNull(options["--failure-log"], options["--failure-log-checksum"]).map(::File)) {
        if (java.nio.file.Files.exists(log.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) || runFiles.count { it.canonicalFile == log.canonicalFile } > 1) {
            System.err.println("mutakt: the assertion failure log requires a separate unused file: $log")
            exitProcess(1)
        }
    }
    // 테스트 JVM이 읽는 클래스패스와 `-javaagent` jar를 한 번 복사해 기준 실행과 모든 변이체가 같은 바이트를 읽게 함
    // ([ClasspathSnapshot]). 작업 디렉터리의 잠금을 쥔 뒤라 앞 러너가 남긴 복사본을 지워도 됨.
    val snapshot = try {
        ClasspathSnapshot.take(
            classpath + gradle?.snapshotInputs.orEmpty(),
            File(workDir, SNAPSHOT_DIR),
            options["--gradle-user-home"]?.let(::File),
            SnapshotLimits(
                maxBytes = options["--snapshot-max-bytes"]?.toLong() ?: SnapshotLimits().maxBytes,
                maxFiles = options["--snapshot-max-files"]?.toLong() ?: SnapshotLimits().maxFiles,
            ),
            warn = System.err::println,
            javaAgents = javaAgentJars(jvmArgs) + gradle?.javaAgents.orEmpty(),
            rootDir = File(options.getValue("--root-dir")),
        ).also { taken ->
            try {
                options["--test-class-names-file"]?.let { taken.requireClasses(File(it).readLines().filter(String::isNotBlank)) }
                gradle?.useSnapshot(taken)
            } catch (e: Throwable) {
                taken.closeAfterRun(e)
                throw e
            }
        }
    } catch (e: SnapshotException) {
        System.err.println(e.message)
        exitProcess(1)
    }
    // 복사본은 어떻게 끝나든 지움. 처리한 실패는 종료 코드 1로, 처리하지 못한 예외는 그대로 던져 끝남. 정상 종료는 전처럼
    // main에서 돌아감.
    var failure: Throwable? = null
    val status = try {
        runMutants(
            options, workDir, maxParallelForks, gradle, snapshot.map(classpath), snapshot.mapJavaAgents(jvmArgs), logCharset,
            snapshot.copyRoot, lockWatch::check,
        )
    } catch (e: Throwable) {
        failure = e
        throw e
    } finally {
        snapshot.closeAfterRun(failure)
    }
    // 잠금을 잃은 채 끝나면 판정의 성패와 상관없이 잃었다고 알림. 끝까지 쥐었을 때만 정상으로 끝나고, `mutate`는 그때만
    // 결과를 내놓음.
    lockWatch.check()
    if (status != 0) exitProcess(status)
}

/** 복사본 검증이나 판정에서 난 오류를 보존함. 남은 복사본은 다음 러너가 시작할 때 지움. */
internal fun ClasspathSnapshot.closeAfterRun(failure: Throwable?, warn: (String) -> Unit = System.err::println) {
    try {
        close()
    } catch (e: Throwable) {
        failure?.addSuppressed(e) ?: warn("mutakt: could not delete the classpath copy: ${e.message}")
    }
}

/** 변이체를 판정함. 처리한 실패는 1을, 그 밖에는 0을 돌려줌. 결과 파일에 쓰기 직전마다 [checkLocks]로 잠금을 확인함. */
private fun runMutants(
    options: Map<String, String>,
    workDir: File,
    maxParallelForks: Int,
    gradle: GradleTestCommand?,
    classpath: List<File>,
    jvmArgs: List<String>,
    logCharset: Charset?,
    copyRoot: File,
    checkLocks: () -> Unit,
): Int {
    val tests = ForkedTests(
        java = File(options.getValue("--java")),
        classpath = classpath,
        jvmArgs = jvmArgs,
        testRunArgs = options.filterKeys { it in TEST_SELECTION_OPTIONS }.flatMap { (name, value) -> listOf(name, value) },
        workDir = workDir,
        rootDir = File(options.getValue("--root-dir")),
        maxParallelForks = maxParallelForks,
        commandFactory = gradle?.let { it::command },
        copyRoot = copyRoot,
        // Gradle 실행 방식은 별도 빌드가 복사본으로 돌았다는 기록을 남겨야 결과를 받음.
        requireClasspathCheck = gradle != null,
    )
    val mutants = try {
        MutantCatalog.read(File(options.getValue("--catalog")))
    } catch (e: InvalidCatalogException) {
        System.err.println(e.message)
        return 1
    }
    fun mutantCount(count: Int) = "$count ${if (count == 1) "mutant is" else "mutants are"}"
    // 판정할 수 없을 때 빈 결과와 사유를 남기고 정상으로 끝남. 사유는 `mutate`가 읽어 알림.
    fun notJudged(reason: String) {
        checkLocks()
        val report = File(options.getValue("--report"))
        report.parentFile?.mkdirs()
        report.writeText("")
        options["--not-judged"]?.let { File(it).apply { parentFile?.mkdirs() }.writeText(reason) }
        println("mutakt: $reason")
    }
    try {
        MutationRunner(
            tests::run,
            runControlTests = tests::runControl,
            timeoutFloorMillis = options["--timeout-floor-millis"]?.toLong() ?: DEFAULT_TIMEOUT_FLOOR_MILLIS,
            maxParallelForks = maxParallelForks,
            testTimeoutMillis = options["--test-timeout-millis"]?.toLong(),
            testMaxParallelForks = options["--test-max-parallel-forks"]?.toInt() ?: 1,
            testFilterTimeoutMultiplier = options["--test-filter-timeout-multiplier"]?.toInt() ?: 1,
            failureRepeats = options["--failure-repeats"]?.toInt() ?: 1,
            // 다 판정할 때까지 아무것도 찍지 않으면 긴 실행이 멈춘 것과 구별되지 않음. `mutate`가 이 줄을 Gradle 로그로 옮김.
            progress = { judged, total -> println("mutakt: judged $judged of $total ${if (total == 1) "mutant" else "mutants"}") },
            warn = System.err::println,
            // 판정 하나가 오래 걸려도 출력이 끊기지 않게 함. 진행 줄처럼 `mutate`가 Gradle 로그로 옮김.
            stillRunning = ::println,
            testsRunningWhenInterrupted = tests::testsRunningWhenInterrupted,
            beforeReport = checkLocks,
        ).run(mutants, File(options.getValue("--report")))
    } catch (_: NoTestClassesException) {
        notJudged("no test classes found, so ${mutantCount(mutants.size)} not judged")
    } catch (_: NoTestsDiscoveredException) {
        // A successful nested Test task has already applied its own no-discovery and filter policies.
        if (gradle == null && options["--fail-on-empty-discovery"] != "false") {
            System.err.println("mutakt: no tests were discovered, and the test task requires a match")
            return 1
        }
        notJudged("no test classes with runnable tests were discovered, so ${mutantCount(mutants.size)} not judged")
    } catch (_: TestTaskSkippedException) {
        notJudged("the test task was skipped because an onlyIf condition is false, so ${mutantCount(mutants.size)} not judged")
    } catch (e: IllegalStateException) {
        System.err.println(e.message)
        // 실패한 테스트는 기준 실행 출력의 끝에 있음. 로그를 열지 않아도 원인이 보이게 함.
        logTail(tests.baselineLog, FAILURE_LINES_SHOWN, tests.testCharset, logCharset).forEach(System.err::println)
        System.err.println("mutakt: full output of the test run without mutants: ${tests.baselineLog}")
        // `test`에서 통과하는 테스트가 여기서만 실패하는 흔한 이유임. 이 설정들은 `mutate`가 따르지 못함.
        // `forkEvery`·`maxParallelForks`로 여러 JVM에 나눠 돌던 클래스는 JVM 하나에 모여 정적 상태가 섞이거나 힙이 모자랄 수 있음.
        // 기준 실행이 이미 통과한 뒤의 실패(강제로 끝난 실행 뒤의 확인 등)에는 맞지 않아 붙이지 않음.
        // ArchUnit 규칙이 모든 변이 지점이 부르는 MutantSwitch를 막으면 기준 실행이 실패함. 사용자 코드의 진짜 위반만 있으면 붙이지 않음.
        if (e is BaselineFailedException && architectureRuleRejectsMutantSwitch(tests.baselineLog)) {
            System.err.println(
                "mutakt: an architecture rule rejects dev.mutakt.runtime.MutantSwitch, which every mutation point calls; " +
                    "allow \"dev.mutakt.runtime..\" or leave architecture tests out of mutated builds (README: Architecture rules)",
            )
        }
        if (e is BaselineFailedException && gradle == null) {
            System.err.println(
                "mutakt: if the tests pass under the test task, check its forkEvery, maxParallelForks, doFirst and doLast; " +
                    "mutate does not apply them",
            )
        }
        return 1
    }
    checkLocks()
    options["--failure-log"]?.let { tests.writeFailureLog(File(it), options["--failure-log-checksum"]?.let(::File)) }
    return 0
}

/**
 * [log]에 ArchUnit의 위반 보고("Architecture Violation")와 `MutantSwitch`의 이름이 모두 있는지. 줄 단위로 읽어 큰 로그도
 * 메모리에 올리지 않음. 두 문구는 ASCII라 어떤 문자셋으로 읽어도 같음.
 */
internal fun architectureRuleRejectsMutantSwitch(log: File): Boolean {
    if (!log.exists()) return false
    var violation = false
    var switch = false
    log.bufferedReader(Charsets.ISO_8859_1).useLines { lines ->
        for (line in lines) {
            if ("Architecture Violation" in line) violation = true
            if ("dev.mutakt.runtime.MutantSwitch" in line) switch = true
            if (violation && switch) return true
        }
    }
    return false
}

/** 작업 디렉터리 안에서 클래스패스 복사본을 두는 디렉터리. 그 안에 실행마다 `<n>` 디렉터리를 둠. 짧은 이름이라 Windows 경로가 덜 길어짐. */
internal const val SNAPSHOT_DIR = "cp"

/** 다른 러너가 작업 디렉터리를 쓰고 있어 시작하지 않았을 때의 종료 코드. */
internal const val EXIT_WORK_DIR_BUSY = 3

/** 쥔 잠금 파일이 지워지거나 바뀌어 멈췄을 때의 종료 코드([LockWatch]). `mutate` 태스크가 같은 값으로 알아봄. */
internal const val EXIT_LOCK_LOST = 4

/** 러너가 끝날 때까지 쥐는 작업 디렉터리 잠금들. GC로 닫히지 않게 붙잡아 둠. */
@Volatile
private var workDirLocks: List<WorkDirLock> = emptyList()

/** 기준 실행이 실패했을 때 Gradle 출력에 보여 줄 로그 줄 수. */
private const val FAILURE_LINES_SHOWN = 40

/**
 * [log]의 마지막 [count]줄. 파일이 없으면 빈 목록임.
 *
 * UTF-8로 읽다가 읽을 수 없는 바이트만 [fallback]으로 읽음. 기준 실행 로그에는 테스트 JVM이 기본 인코딩으로 쓴
 * 부분이 한 줄 안에도 섞일 수 있음([ForkedTests.baselineLog]). 두 인코딩 모두 유효한 바이트는 UTF-8로 해석함.
 *
 * 로그 크기에는 제한이 없어서 끝에서부터 줄바꿈을 찾고 줄마다 앞의 [LINE_BYTES]만 읽음. 전부 읽으면 큰 로그에서
 * 메모리가 모자람. 더 긴 줄은 잘랐다고 덧붙임. 긴 줄을 버리면 그 앞의 실패한 테스트 이름·메시지도 보이지 않음. 줄
 * 전체는 뒤이어 경로를 알리는 로그 파일에 있음.
 */
internal fun logTail(log: File, count: Int, fallback: Charset = Charsets.UTF_8, explicitCharset: Charset? = null): List<String> {
    if (!log.exists()) return emptyList()
    RandomAccessFile(log, "r").use { file ->
        val length = file.length()
        if (length == 0L) return emptyList()
        // 파일 끝의 줄바꿈은 마지막 줄을 끝낼 뿐 그 뒤에 빈 줄을 만들지 않음.
        file.seek(length - 1)
        val end = if (file.read() == '\n'.code) length - 1 else length
        // 줄의 시작 위치를 끝에서부터 모음. 긴 줄도 그 시작까지 훑기만 하고 담지 않아 메모리를 더 쓰지 않음.
        val starts = ArrayDeque<Long>()
        val chunk = ByteArray(64 * 1024)
        var position = end
        while (position > 0 && starts.size < count) {
            val size = minOf(chunk.size.toLong(), position).toInt()
            position -= size
            file.seek(position)
            file.readFully(chunk, 0, size)
            for (i in size - 1 downTo 0) {
                if (chunk[i] == '\n'.code.toByte() && starts.size < count) starts.addFirst(position + i + 1)
            }
        }
        // 줄바꿈이 모자라면 파일의 첫 줄부터임.
        if (starts.size < count) starts.addFirst(0)
        // 줄은 다음 줄 바로 앞의 줄바꿈에서 끝남.
        val ends = starts.drop(1).map { it - 1 } + end
        return starts.zip(ends) { start, lineEnd -> lineHead(file, start, lineEnd, fallback, explicitCharset) }
    }
}

/** [file]의 [start]부터 [end] 앞까지인 줄. 앞의 [LINE_BYTES]만 읽고, 더 길면 잘랐다고 덧붙임. */
private fun lineHead(file: RandomAccessFile, start: Long, end: Long, fallback: Charset, explicitCharset: Charset?): String {
    val bytes = ByteArray(minOf(end - start, LINE_BYTES).toInt())
    file.seek(start)
    file.readFully(bytes)
    // Windows의 테스트 JVM은 줄을 CRLF로 끝냄.
    val complete = bytes.size.toLong() == end - start
    val decoded = when {
        explicitCharset == null -> decodeLine(bytes, complete, fallback)
        complete -> bytes.toString(explicitCharset)
        else -> decodePrefix(bytes, explicitCharset)
    }
    return if (complete) decoded.removeSuffix("\r") else decoded + "... (line cut)"
}

/** 잘린 줄은 뒤에 바이트가 더 있음. 중간의 오류만 대체하고 끝에서 잘린 글자는 디코더에 남겨 둠. */
private fun decodePrefix(bytes: ByteArray, charset: Charset): String {
    val decoder = charset.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    val chars = CharBuffer.allocate(ceil(bytes.size * decoder.maxCharsPerByte()).toInt())
    decoder.decode(ByteBuffer.wrap(bytes), chars, false)
    return chars.flip().toString()
}

/**
 * 로그 한 줄의 [bytes]를 읽은 글자. UTF-8로 읽을 수 없는 부분만 [fallback]으로 읽음. 줄의 앞부분만이면([complete]가
 * 거짓) 자른 자리에서 반만 들어온 끝 글자는 UTF-8 오류로 보지 않고 뺌. 깨진 글자(�)로 남기지 않음.
 */
private fun decodeLine(bytes: ByteArray, complete: Boolean, fallback: Charset): String {
    val input = ByteBuffer.wrap(bytes)
    val chars = CharBuffer.allocate(bytes.size)
    val utf8 = Charsets.UTF_8.newDecoder()
    return buildString {
        while (input.hasRemaining()) {
            chars.clear()
            val result = utf8.reset().decode(input, chars, complete)
            append(chars.flip())
            if (!result.isError) break
            // 한 줄에 두 인코딩이 섞여도 이미 읽힌 UTF-8 부분을 다시 다른 인코딩으로 바꾸지 않음.
            val start = input.position()
            val native = if (fallback == Charsets.UTF_8) null else
                (1..minOf(8, input.remaining())).firstNotNullOfOrNull { size ->
                    try {
                        fallback.newDecoder().decode(ByteBuffer.wrap(bytes, start, size)).toString()
                            .takeIf { it.isNotEmpty() }?.let { size to it }
                    } catch (_: CharacterCodingException) {
                        null
                    }
                }
            if (native != null) {
                append(native.second)
                input.position(start + native.first)
            } else {
                // 줄을 자른 뒤에도 디코더가 더 기다리는 경우만 뺌. 이미 확정된 오류는 대체 문자로 표시함.
                if (!complete && fallback.newDecoder().decode(input.duplicate(), chars.clear(), false).isUnderflow) break
                append('\uFFFD')
                input.position(start + result.length())
            }
        }
    }
}

/** [logTail]이 줄마다 읽는 앞부분의 크기. 실패한 테스트의 예외와 메시지 앞부분이 들어감. 나머지는 로그 파일에 있음. */
private const val LINE_BYTES = 8L * 1024
