@file:JvmName("TestRunMain")

package dev.mutakt.runner

import org.junit.platform.engine.discovery.DiscoverySelectors.selectClasspathRoots
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import org.junit.platform.launcher.listeners.SummaryGeneratingListener
import java.io.File

/**
 * 테스트를 한 번 돌리는 JVM의 진입점. [ForkedTests]가 실행마다 새로 띄움.
 *
 * 켤 변이체는 `-Dmutakt.mutant`로 받고, 런타임의 `activeMutant`가 시작할 때 읽음. 인자는
 * `--test-classes <디렉터리>[:<디렉터리>…] --result <결과 파일>`이고, 결과 파일에 `성공 수 실패 수`를 씀.
 * 결과 파일이 없으면 테스트가 끝나기 전에 JVM이 끝난 것임.
 */
fun main(args: Array<String>) {
    // 러너가 먼저 끝나면(빌드 취소 등) 이 JVM도 끝냄. 아니면 주인 없는 테스트 JVM이 남아 계속 돎.
    ProcessHandle.current().parent().ifPresent { it.onExit().thenRun { Runtime.getRuntime().halt(1) } }
    val options = args.toList().chunked(2).associate { (name, value) -> name to value }
    val testRoots = options.getValue("--test-classes").split(File.pathSeparator)
        .filter { it.isNotEmpty() }
        .map { File(it).toPath() }
        .toSet()

    val request = LauncherDiscoveryRequestBuilder.request().selectors(selectClasspathRoots(testRoots)).build()
    val listener = SummaryGeneratingListener()
    LauncherFactory.create().execute(request, listener)
    // 실패 수에는 테스트 클래스 초기화(@BeforeAll 등) 실패도 들어감.
    File(options.getValue("--result")).writeText("${listener.summary.testsSucceededCount} ${listener.summary.totalFailureCount}")
    // 테스트가 띄우고 멈추지 않은 스레드가 있어도 기다리지 않고 끝냄. 기다리면 시간 초과로 잘못 판정됨.
    Runtime.getRuntime().halt(0)
}
