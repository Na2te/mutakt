@file:JvmName("TestRunMain")

package dev.mutakt.runner

import dev.mutakt.runtime.MutantSwitch.MUTANT_PROPERTY
import org.junit.platform.engine.Filter
import org.junit.platform.engine.discovery.DiscoverySelectors.selectClass
import org.junit.platform.engine.support.descriptor.ClassSource
import org.junit.platform.engine.support.descriptor.MethodSource
import org.junit.platform.launcher.EngineFilter
import org.junit.platform.launcher.TagFilter
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import org.junit.platform.launcher.listeners.SummaryGeneratingListener
import java.io.File
import java.io.PrintWriter
import java.lang.reflect.Modifier
import kotlin.streams.toList
import kotlin.system.exitProcess

/** 어떤 테스트를 돌릴지 고르는 옵션. 러너가 받은 그대로 테스트 JVM에 넘김. */
internal val TEST_SELECTION_OPTIONS =
    setOf("--include-tags", "--exclude-tags", "--include-engines", "--exclude-engines", "--test-class-names-file", "--test-framework")

/**
 * 테스트를 한 번 돌리는 JVM의 진입점. [ForkedTests]가 실행마다 새로 띄움.
 *
 * 켤 변이체는 `-Dmutakt.mutant`로 받고, 런타임의 `activeMutant`가 시작할 때 읽음. 인자는
 * `--result <결과 파일>`과 [TEST_SELECTION_OPTIONS]이고, 결과 파일에
 * `성공 수 실패 수`를 씀. 클래스 파일이 없으면 [NO_TEST_CLASSES_RESULT], 파일이 있지만 테스트를 발견하지 못하면
 * [NO_TESTS_DISCOVERED_RESULT]를 씀. 결과 파일이 없으면 테스트가 끝나기 전에 JVM이 끝난 것임.
 */
fun main(args: Array<String>) {
    // 테스트가 System.out을 바꿔도 러너의 진단은 시작할 때 연결된 로그에 남김.
    val diagnosticOutput = System.out
    val mutantRun = !System.getProperty(MUTANT_PROPERTY).isNullOrEmpty()
    // 러너가 먼저 끝나면(빌드 취소 등) 이 JVM도 끝냄. 아니면 주인 없는 테스트 JVM이 남아 계속 돎.
    ProcessHandle.current().parent().ifPresent {
        it.onExit().thenRun {
            restoreSecurityManager()
            endHelperProcesses()
            Runtime.getRuntime().halt(1)
        }
    }
    // 테스트가 `System.exit`으로 끝내는 경우까지 막으려고 shutdown hook으로 둠.
    Runtime.getRuntime().addShutdownHook(Thread(::endHelperProcesses))
    val options = args.toList().chunked(2).associate { (name, value) -> name to value }

    // `mutate`가 `test` 태스크처럼 고른 클래스를 그 순서대로 돌림. 클래스패스 루트로 넘기면 JUnit이 순서를 정하고,
    // 클래스를 하나씩 받아야 테스트를 찾는 엔진(Kotest 6.0~6.1.7)은 테스트를 찾지 못함.
    val loader = Thread.currentThread().contextClassLoader
    // `useTestNG()`의 `test`는 안쪽 클래스도 따로 돌려 빼지 않음.
    val framework = options["--test-framework"]
    val classFiles = classFileReader(loader)
    val resultFile = File(options.getValue("--result"))
    val candidates = File(options.getValue("--test-class-names-file")).readLines().filter(String::isNotBlank)
    val selectors = candidates.filter { framework == "testng" || !runsOnlyThroughEnclosingClass(it, loader) }
        .filter { framework != "junit4" || isGradleJUnit4Test(it.replace('.', '/'), classFiles) }
        .map { selectClass(it) }
    if (selectors.isEmpty()) {
        writeResult(resultFile, if (candidates.isEmpty()) NO_TEST_CLASSES_RESULT else NO_TESTS_DISCOVERED_RESULT)
        exitProcess(0)
    }
    val request = LauncherDiscoveryRequestBuilder.request().selectors(selectors).filters(*filters(options)).build()
    val listener = SummaryGeneratingListener()
    val identities = FailureIdentities()
    try {
        val running = RunningTests(File(resultFile.parentFile, "running-tests.txt"))
        LauncherFactory.create().execute(request, listener, running, identities)
    } catch (e: Throwable) {
        // JUnit은 OutOfMemoryError 같은 오류를 실패로 바꾸지 않고 다시 던짐. 그대로 두면 테스트가 남긴 일반 스레드 때문에
        // JVM이 끝나지 않아, 시간 제한이 없는 기준 실행은 영영 기다림. 결과 파일 없이 끝내면 러너가 결과 없이 끝난 실행으로 판정함.
        runCatching { e.printStackTrace(diagnosticOutput) }
        restoreSecurityManager()
        endHelperProcesses()
        Runtime.getRuntime().halt(UNRECOVERABLE_ERROR_EXIT)
    }
    // 테스트가 둔 SecurityManager가 아래의 결과 쓰기와 `exit`을 막지 않게 함.
    restoreSecurityManager()
    // 실패한 테스트의 이름·메시지·스택을 표준 출력에 남김. 기준 실행에서는 이 출력이 로그 파일로 감. [ForkedTests]가
    // 표준 출력을 UTF-8로 두어 같은 인코딩으로 씀. JDK 17의 `PrintWriter(System.out)`은 `file.encoding`으로 씀.
    listener.summary.printFailuresTo(PrintWriter(diagnosticOutput, true, Charsets.UTF_8))
    // 실패 수에는 테스트 클래스 초기화(@BeforeAll 등) 실패도 들어감.
    val summary = listener.summary
    // 반복 실행과 비교하는 값이라 실행마다 바뀔 수 있는 표시 이름은 뺌([FailureIdentities]). 표시 이름은 위 요약에 있음.
    val details = if (summary.totalFailureCount > 0 && (mutantRun || options["--verification-control"] == "true")) FailureDetails() else null
    val failures = summary.failures.map { failure ->
        val test = failure.testIdentifier
        val id = escapeField(identities.of(test))
        if (details != null) runCatching {
            val owner = when (val source = test.source.orElse(null)) {
                is MethodSource -> source.className
                is ClassSource -> source.className
                else -> null
            }
            details.record(id, failure.exception.javaClass.name, failure.exception, owner)
        }
        id
    }.distinct()
    if (details != null) runCatching { details.write(resultFile.absoluteFile.parentFile) }
    // An empty dynamic factory or a disabled suite still has a container under its engine.
    val empty = summary.testsFoundCount == 0L && summary.totalFailureCount == 0L &&
        summary.containersSkippedCount == 0L && summary.containersAbortedCount == 0L &&
        identities.hasOnlyEngineRoots
    if (empty) writeResult(resultFile, NO_TESTS_DISCOVERED_RESULT)
    else writeTestResult(resultFile, summary.testsSucceededCount, summary.totalFailureCount, failures)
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

/** JUnit이 다시 던진 오류로 테스트 JVM을 끝낼 때의 종료 코드. 러너는 결과 파일이 없다는 것만 봄. */
private const val UNRECOVERABLE_ERROR_EXIT = 3

/** JVM이 시작할 때의 SecurityManager. `test` 태스크가 `-Djava.security.manager`로 두지 않았으면 null임. */
@Suppress("DEPRECATION")
private val startupSecurityManager: SecurityManager? = System.getSecurityManager()

/**
 * 테스트가 바꾼 SecurityManager를 JVM이 시작할 때의 것으로 되돌림. Gradle의 `test` 태스크도 테스트를 마치면 이렇게 함.
 *
 * `System.exit`을 막는 SecurityManager가 남으면 이 JVM의 `exit`·`halt`도 막힘. 그러면 테스트가 남긴 일반 스레드 때문에
 * 결과를 쓰고도 끝나지 않음. JDK 24부터는 SecurityManager를 둘 수 없어 늘 null이므로 아무것도 하지 않음.
 */
@Suppress("DEPRECATION")
private fun restoreSecurityManager() {
    if (System.getSecurityManager() === startupSecurityManager) return
    try {
        System.setSecurityManager(startupSecurityManager)
    } catch (e: SecurityException) {
        // 되돌리기까지 막는 SecurityManager이면 방법이 없음. JVM이 끝나지 않는 까닭을 로그에 남김.
        System.err.println("mutakt: cannot remove the SecurityManager a test installed, so this JVM may not end: $e")
    }
}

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

/**
 * `test` 태스크가 따로 고르지 않고 바깥 클래스를 통해서만 돌리는 클래스인지. Gradle이 `useJUnitPlatform()`과
 * `useJUnit()`으로 돌릴 때와 같은 조건임. `useTestNG()`이면 Gradle이 안쪽 클래스도 따로 돌려 이 조건을 쓰지 않음.
 *
 * 안쪽 클래스(`inner class`, JUnit 5의 `@Nested`)와 JUnit 4 `@RunWith(Enclosed::class)` 안의 클래스가 그럼. 이
 * 클래스의 파일은 `*IT.class`처럼 바깥 클래스만 빼는 패턴에 맞지 않음. 따로 고르면 `test`가 빼는 테스트가 돌아
 * 변이체를 잘못 잡거나 기준 실행이 실패함. 그 밖의 정적 중첩 클래스(`inner` 없는 중첩 클래스)는 `test`처럼 따로 돎.
 *
 * `test`처럼 클래스를 초기화하지 않고 읽음. 읽지 못하는 클래스는 그대로 고름. 그 오류는 JUnit이 알림.
 */
private fun runsOnlyThroughEnclosingClass(name: String, loader: ClassLoader): Boolean = try {
    val testClass = Class.forName(name, false, loader)
    when {
        testClass.enclosingClass == null -> false
        !Modifier.isStatic(testClass.modifiers) -> true
        else -> isInsideEnclosedRunner(testClass, loader)
    }
} catch (e: ReflectiveOperationException) {
    false
} catch (e: LinkageError) {
    false
}

/**
 * [testClass]의 가장 바깥 클래스에 JUnit 4의 `@RunWith(Enclosed::class)`가 붙었는지. Gradle의 JUnit Platform 실행기처럼
 * Vintage 엔진이 있을 때만 봄. 엔진이 없으면 JUnit 4 테스트가 돌지 않아 고르든 빼든 같음. 러너는 JUnit 4 없이 컴파일해서
 * 이름으로 찾음.
 */
private fun isInsideEnclosedRunner(testClass: Class<*>, loader: ClassLoader): Boolean {
    Class.forName("org.junit.vintage.engine.VintageTestEngine", false, loader)
    val outermost = generateSequence(testClass) { it.enclosingClass }.last()
    return outermost.junit4Runner()?.name == "org.junit.experimental.runners.Enclosed"
}

/** Read the inherited runner annotation using the test class's own JUnit 4. */
internal fun Class<*>.junit4Runner(): Class<*>? {
    val runWith = Class.forName("org.junit.runner.RunWith", false, classLoader).asSubclass(Annotation::class.java)
    val annotation = getAnnotation(runWith) ?: return null
    return runWith.getMethod("value").invoke(annotation) as Class<*>
}

/** [isGradleJUnit4Test]에 넘길 클래스 파일 읽기. `test`가 클래스패스에서 클래스 파일을 찾는 것과 같음. */
private fun classFileReader(loader: ClassLoader): (String) -> ByteArray? = { internalName ->
    runCatching { loader.getResourceAsStream("$internalName.class")?.use { it.readBytes() } }.getOrNull()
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
