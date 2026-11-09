package dev.mutakt.runner

import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.PrintStream
import java.io.RandomAccessFile
import java.nio.charset.Charset
import kotlin.system.exitProcess

/**
 * 러너 진입점. Gradle의 `mutate` 태스크가 별도 JVM으로 띄우고, 이 JVM이 테스트 JVM을 실행마다 새로 띄움.
 *
 * 인자는 `--catalog <목록 파일> --report <결과 파일>
 * --classpath-file <파일> --jvm-args-file <파일> --java <java 실행 파일> --work-dir <작업 디렉터리>
 * --root-dir <빌드 루트 디렉터리> [--max-parallel-forks <수>] [--test-timeout-millis <밀리초>
 * --test-max-parallel-forks <수>]`와 [TEST_SELECTION_OPTIONS]임. 클래스패스 파일에는 테스트 JVM의 클래스패스를 한 줄에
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
    val maxParallelForks = options["--max-parallel-forks"]?.toInt() ?: 1
    val tests = ForkedTests(
        java = File(options.getValue("--java")),
        classpath = File(options.getValue("--classpath-file")).readLines().filter { it.isNotBlank() }.map(::File),
        jvmArgs = File(options.getValue("--jvm-args-file")).readText().split('\u0000').filter { it.isNotEmpty() },
        testRunArgs = options.filterKeys { it in TEST_SELECTION_OPTIONS }.flatMap { (name, value) -> listOf(name, value) },
        workDir = File(options.getValue("--work-dir")),
        rootDir = File(options.getValue("--root-dir")),
        maxParallelForks = maxParallelForks,
    )
    val mutants = MutantCatalog.read(File(options.getValue("--catalog")))
    try {
        MutationRunner(
            tests::run,
            maxParallelForks = maxParallelForks,
            testTimeoutMillis = options["--test-timeout-millis"]?.toLong(),
            testMaxParallelForks = options["--test-max-parallel-forks"]?.toInt() ?: 1,
            // 다 판정할 때까지 아무것도 찍지 않으면 긴 실행이 멈춘 것과 구별되지 않음. `mutate`가 이 줄을 Gradle 로그로 옮김.
            progress = { judged, total -> println("mutakt: judged $judged of $total ${if (total == 1) "mutant" else "mutants"}") },
            warn = System.err::println,
            // 판정 하나가 오래 걸려도 출력이 끊기지 않게 함. 진행 줄처럼 `mutate`가 Gradle 로그로 옮김.
            stillRunning = ::println,
        ).run(mutants, File(options.getValue("--report")))
    } catch (e: IllegalStateException) {
        System.err.println(e.message)
        // 실패한 테스트는 기준 실행 출력의 끝에 있음. 로그를 열지 않아도 원인이 보이게 함.
        logTail(tests.baselineLog, FAILURE_LINES_SHOWN).forEach(System.err::println)
        System.err.println("mutakt: full output of the test run without mutants: ${tests.baselineLog}")
        // `test`에서 통과하는 테스트가 여기서만 실패하는 흔한 이유임. 이 설정들은 `mutate`가 따르지 못함.
        // `forkEvery`·`maxParallelForks`로 여러 JVM에 나눠 돌던 클래스는 JVM 하나에 모여 정적 상태가 섞이거나 힙이 모자랄 수 있음.
        // 기준 실행이 이미 통과한 뒤의 실패(강제로 끝난 실행 뒤의 확인 등)에는 맞지 않아 붙이지 않음.
        if (e is BaselineFailedException) {
            System.err.println(
                "mutakt: if the tests pass under the test task, check its forkEvery, maxParallelForks, doFirst and doLast; " +
                    "mutate does not apply them",
            )
        }
        exitProcess(1)
    }
}

/** 기준 실행이 실패했을 때 Gradle 출력에 보여 줄 로그 줄 수. */
private const val FAILURE_LINES_SHOWN = 40

/**
 * UTF-8 [log]의 마지막 [count]줄. 파일이 없으면 빈 목록임.
 *
 * 로그 크기에는 제한이 없어서 끝의 [TAIL_BYTES]만 읽음. 전부 읽으면 큰 로그에서 메모리가 모자람. 그러면 실패한
 * 테스트도 로그 경로도 보여 주지 못함.
 */
internal fun logTail(log: File, count: Int): List<String> {
    if (!log.exists()) return emptyList()
    RandomAccessFile(log, "r").use { file ->
        val length = file.length()
        val start = maxOf(0L, length - TAIL_BYTES)
        val bytes = ByteArray((length - start).toInt())
        file.seek(start)
        file.readFully(bytes)
        val lines = bytes.inputStream().reader(Charsets.UTF_8).readLines()
        // 앞을 건너뛰었으면 중간부터 읽었을 수 있는 첫 줄을 버림.
        return (if (start > 0) lines.drop(1) else lines).takeLast(count)
    }
}

/** [logTail]이 읽는 로그 끝의 크기. 긴 줄이 섞여도 보여 줄 줄이 대개 다 들어감. */
private const val TAIL_BYTES = 1024L * 1024
