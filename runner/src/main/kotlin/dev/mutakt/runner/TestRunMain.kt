@file:JvmName("TestRunMain")

package dev.mutakt.runner

import org.junit.platform.engine.Filter
import org.junit.platform.engine.discovery.DiscoverySelectors.selectClass
import org.junit.platform.engine.discovery.DiscoverySelectors.selectClasspathRoots
import org.junit.platform.launcher.EngineFilter
import org.junit.platform.launcher.TagFilter
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import org.junit.platform.launcher.listeners.SummaryGeneratingListener
import java.io.File
import java.io.PrintWriter
import kotlin.system.exitProcess

/** 어떤 테스트를 돌릴지 고르는 옵션. 러너가 받은 그대로 테스트 JVM에 넘김. */
internal val TEST_SELECTION_OPTIONS =
    setOf("--include-tags", "--exclude-tags", "--include-engines", "--exclude-engines", "--test-class-names-file")

/**
 * 테스트를 한 번 돌리는 JVM의 진입점. [ForkedTests]가 실행마다 새로 띄움.
 *
 * 켤 변이체는 `-Dmutakt.mutant`로 받고, 런타임의 `activeMutant`가 시작할 때 읽음. 인자는
 * `--test-classes <디렉터리>[:<디렉터리>…] --result <결과 파일>`과 [TEST_SELECTION_OPTIONS]이고, 결과 파일에
 * `성공 수 실패 수`를 씀. 결과 파일이 없으면 테스트가 끝나기 전에 JVM이 끝난 것임.
 */
fun main(args: Array<String>) {
    // 러너가 먼저 끝나면(빌드 취소 등) 이 JVM도 끝냄. 아니면 주인 없는 테스트 JVM이 남아 계속 돎.
    ProcessHandle.current().parent().ifPresent {
        it.onExit().thenRun {
            endHelperProcesses()
            Runtime.getRuntime().halt(1)
        }
    }
    // 테스트가 `System.exit`으로 끝내는 경우까지 막으려고 shutdown hook으로 둠.
    Runtime.getRuntime().addShutdownHook(Thread(::endHelperProcesses))
    val options = args.toList().chunked(2).associate { (name, value) -> name to value }
    val testRoots = options.getValue("--test-classes").split(File.pathSeparator)
        .filter { it.isNotEmpty() }
        .map { File(it).toPath() }
        .toSet()

    // 클래스 이름 목록이 있으면 그 클래스만 돌림. `test` 태스크의 include·exclude를 적용한 결과임.
    val selectors = options["--test-class-names-file"]
        ?.let { file -> File(file).readLines().filter { it.isNotBlank() }.map { selectClass(it) } }
        ?: selectClasspathRoots(testRoots)
    val request = LauncherDiscoveryRequestBuilder.request().selectors(selectors).filters(*filters(options)).build()
    val listener = SummaryGeneratingListener()
    LauncherFactory.create().execute(request, listener)
    // 실패한 테스트의 이름·메시지·스택을 표준 출력에 남김. 기준 실행에서는 이 출력이 로그 파일로 감.
    listener.summary.printFailuresTo(PrintWriter(System.out, true))
    // 실패 수에는 테스트 클래스 초기화(@BeforeAll 등) 실패도 들어감.
    File(options.getValue("--result")).writeText("${listener.summary.testsSucceededCount} ${listener.summary.totalFailureCount}")
    // 판정은 이미 결과 파일에 있음. 테스트가 등록한 hook이 끝나지 않으면 강제로 끝냄. 아니면 시간 초과로 잘못 판정됨.
    Thread {
        Thread.sleep(SHUTDOWN_LIMIT_MILLIS)
        Runtime.getRuntime().halt(0)
    }.apply { isDaemon = true }.start()
    // `exit`는 테스트가 등록한 shutdown hook을 돌리고, 테스트가 남긴 일반 스레드는 기다리지 않음.
    exitProcess(0)
}

/** 테스트 JVM을 끝낼 때 shutdown hook을 기다리는 시간. */
private const val SHUTDOWN_LIMIT_MILLIS = 5_000L

/**
 * 테스트가 띄우고 끝내지 않은 프로세스를 끝냄. 남으면 포트나 파일을 쥔 채로 다음 실행의 판정을 흐림.
 *
 * Windows가 콘솔 프로그램마다 자식으로 붙이는 `conhost.exe`는 이 JVM 자신의 콘솔이라 건드리지 않음.
 */
private fun endHelperProcesses() {
    destroyAll(
        ProcessHandle.current().descendants().toList().filterNot { process ->
            process.info().command().map { it.endsWith("conhost.exe", ignoreCase = true) }.orElse(false)
        },
    )
}

/** 태그·엔진 옵션을 JUnit Platform 필터로 바꿈. 값은 쉼표로 이어져 있음(태그와 엔진 ID에는 쉼표를 쓸 수 없음). */
private fun filters(options: Map<String, String>): Array<Filter<*>> {
    fun values(name: String) = options[name]?.split(',')
    return listOfNotNull(
        values("--include-tags")?.let { TagFilter.includeTags(it) },
        values("--exclude-tags")?.let { TagFilter.excludeTags(it) },
        values("--include-engines")?.let { EngineFilter.includeEngines(it) },
        values("--exclude-engines")?.let { EngineFilter.excludeEngines(it) },
    ).toTypedArray()
}
