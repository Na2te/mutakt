package dev.mutakt.runner

import dev.mutakt.compiler.MutantCatalog
import org.junit.platform.engine.discovery.DiscoverySelectors.selectClasspathRoots
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import org.junit.platform.launcher.listeners.SummaryGeneratingListener
import java.io.File
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Path

/**
 * 러너 진입점. Gradle의 `mutate` 태스크가 별도 JVM으로 띄움.
 *
 * 인자는 `--catalog <목록 파일> --report <결과 파일> --test-classes <테스트 클래스 디렉터리>[:<디렉터리>…]
 * --classpath-file <테스트 클래스패스 파일>`임. 테스트 클래스패스(대상 모듈·테스트·테스트 엔진)는 한 줄에 경로
 * 하나씩 적은 파일로 받음. 명령줄로 넘기면 Windows의 명령줄 길이 제한에 걸릴 수 있음.
 *
 * 러너 JVM의 클래스패스에는 러너·JUnit Launcher·변이체 스위치(`mutakt-runtime`)만 있어야 함. 사용자 코드가 여기
 * 섞이면 실행끼리 클래스를 같이 써서 [runIsolated]의 격리가 깨짐.
 */
fun main(args: Array<String>) {
    val options = args.toList().chunked(2).associate { (name, value) -> name to value }
    val catalog = File(options.getValue("--catalog"))
    val report = File(options.getValue("--report"))
    val testRoots = options.getValue("--test-classes").split(File.pathSeparator).map { File(it).toPath() }.toSet()
    val testClasspath = File(options.getValue("--classpath-file")).readLines()
        .filter { it.isNotBlank() }
        .map { File(it).toURI().toURL() }

    val exit = MutationRunner({ runIsolated(testClasspath, testRoots) }).run(MutantCatalog.read(catalog), report)
    // exit가 아니라 halt임. 시간 초과 변이체가 직접 띄운 일반 스레드가 남아 있으면 exit는 끝나지 않을 수 있음.
    Runtime.getRuntime().halt(exit)
}

/**
 * [classpath]를 새 클래스로더로 읽어 [testRoots]의 테스트를 한 번 돌림.
 *
 * 실행마다 사용자 코드와 테스트를 새로 읽어, 앞 실행에서 초기화된 static 필드·`lazy`·`object`가 다음 실행에
 * 남지 않게 함. 변이체 스위치는 부모 클래스로더(러너 쪽)가 먼저 찾아서, 러너가 켠 변이체를 사용자 코드도 봄.
 * 시스템 프로퍼티·파일·사용자가 띄운 스레드처럼 JVM 전체에 걸친 상태는 격리하지 못함.
 */
private fun runIsolated(classpath: List<URL>, testRoots: Set<Path>): TestRun {
    val thread = Thread.currentThread()
    val previous = thread.contextClassLoader
    return URLClassLoader(classpath.toTypedArray(), MutationRunner::class.java.classLoader).use { loader ->
        // JUnit은 테스트 엔진과 테스트 클래스를 컨텍스트 클래스로더로 찾음.
        thread.contextClassLoader = loader
        try {
            val request = LauncherDiscoveryRequestBuilder.request().selectors(selectClasspathRoots(testRoots)).build()
            val listener = SummaryGeneratingListener()
            LauncherFactory.create().execute(request, listener)
            // 실패 수에는 테스트 클래스 초기화(@BeforeAll 등) 실패도 들어감.
            TestRun(listener.summary.testsSucceededCount, listener.summary.totalFailureCount)
        } finally {
            thread.contextClassLoader = previous
        }
    }
}
