package dev.mutakt.runner

import java.io.File
import kotlin.system.exitProcess

/**
 * 러너 진입점. Gradle의 `mutate` 태스크가 별도 JVM으로 띄우고, 이 JVM이 테스트 JVM을 실행마다 새로 띄움.
 *
 * 인자는 `--catalog <목록 파일> --report <결과 파일>
 * --classpath-file <파일> --jvm-args-file <파일> --java <java 실행 파일> --work-dir <작업 디렉터리>
 * --root-dir <빌드 루트 디렉터리> [--max-parallel-forks <수>]`와 [TEST_SELECTION_OPTIONS]임. 클래스패스 파일에는
 * 테스트 JVM의 클래스패스를 한 줄에 하나씩, JVM 인자 파일에는 테스트 JVM의 인자를 NUL로 구분해 적음. 동시 실행 수는
 * 주지 않으면 1임.
 */
fun main(args: Array<String>) {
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
        MutationRunner(tests::run, maxParallelForks = maxParallelForks).run(mutants, File(options.getValue("--report")))
    } catch (e: IllegalStateException) {
        System.err.println(e.message)
        // 실패한 테스트는 기준 실행 출력의 끝에 있음. 로그를 열지 않아도 원인이 보이게 함.
        tests.baselineLog.takeIf { it.exists() }
            ?.readLines(nativeCharset)
            ?.takeLast(FAILURE_LINES_SHOWN)
            ?.forEach(System.err::println)
        System.err.println("mutakt: full output of the test run without mutants: ${tests.baselineLog}")
        // `test`에서 통과하는 테스트가 여기서만 실패하는 흔한 이유임. 이 설정들은 `mutate`가 따르지 못함.
        // 기준 실행이 이미 통과한 뒤의 실패(강제로 끝난 실행 뒤의 확인 등)에는 맞지 않아 붙이지 않음.
        if (e is BaselineFailedException) {
            System.err.println("mutakt: if the tests pass under the test task, check its forkEvery, doFirst and doLast; mutate does not apply them")
        }
        exitProcess(1)
    }
}

/** 기준 실행이 실패했을 때 Gradle 출력에 보여 줄 로그 줄 수. */
private const val FAILURE_LINES_SHOWN = 40
