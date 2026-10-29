package dev.mutakt.runner

import dev.mutakt.compiler.MutantCatalog
import org.junit.platform.engine.discovery.DiscoverySelectors.selectClasspathRoots
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import org.junit.platform.launcher.listeners.SummaryGeneratingListener
import java.io.File

/**
 * 러너 진입점. Gradle의 `mutate` 태스크가 별도 JVM으로 띄움.
 *
 * 인자는 `--catalog <목록 파일> --report <결과 파일> --test-classes <테스트 클래스 디렉터리>[:<디렉터리>…]`임.
 * 클래스패스에는 변이를 넣어 컴파일한 대상 모듈과 그 테스트, 테스트 엔진(JUnit Jupiter 등)이 있어야 함.
 */
fun main(args: Array<String>) {
    val options = args.toList().chunked(2).associate { (name, value) -> name to value }
    val catalog = File(options.getValue("--catalog"))
    val report = File(options.getValue("--report"))
    val testRoots = options.getValue("--test-classes").split(File.pathSeparator).map { File(it).toPath() }.toSet()

    // 테스트 클래스 디렉터리에서 테스트를 찾아 JUnit Platform으로 돌림. 테스트가 하나도 없으면 통과로 치지 않음.
    val runTests = {
        val request = LauncherDiscoveryRequestBuilder.request().selectors(selectClasspathRoots(testRoots)).build()
        val listener = SummaryGeneratingListener()
        LauncherFactory.create().execute(request, listener)
        listener.summary.testsFoundCount > 0 && listener.summary.totalFailureCount == 0L
    }
    val exit = MutationRunner(runTests).run(MutantCatalog.read(catalog), report)
    // exit가 아니라 halt임. 시간 초과 변이체가 직접 띄운 일반 스레드가 남아 있으면 exit는 끝나지 않을 수 있음.
    Runtime.getRuntime().halt(exit)
}
