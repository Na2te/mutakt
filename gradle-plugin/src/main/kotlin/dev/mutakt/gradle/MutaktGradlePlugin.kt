package dev.mutakt.gradle

import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.Task
import org.gradle.api.artifacts.ResolveException
import org.gradle.api.attributes.java.TargetJvmVersion
import org.gradle.api.file.FileCollection
import org.gradle.api.plugins.JavaPlugin
import org.gradle.api.provider.Provider
import org.gradle.api.provider.SetProperty
import org.gradle.api.publish.ivy.tasks.PublishToIvyRepository
import org.gradle.api.publish.maven.tasks.AbstractPublishToMaven
import org.gradle.api.publish.maven.tasks.PublishToMavenRepository
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.junit.JUnitOptions
import org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions
import org.gradle.api.tasks.testing.testng.TestNGOptions
import org.gradle.util.GradleVersion
import org.jetbrains.kotlin.buildtools.api.ExperimentalBuildToolsApi
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.plugin.KotlinBasePlugin
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilerPluginSupportPlugin
import org.jetbrains.kotlin.gradle.plugin.SubpluginArtifact
import org.jetbrains.kotlin.gradle.plugin.SubpluginOption
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmCompilerOptions
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap

/** 빌드가 `mutakt.properties`에 넣어 준 이 플러그인의 그룹·버전. 런타임·러너·컴파일러 플러그인도 같은 좌표로 받음. */
private val COORDINATES = Properties().apply {
    MutaktGradlePlugin::class.java.getResourceAsStream("/mutakt.properties")!!.use(::load)
}
internal val GROUP = COORDINATES.getProperty("group")
internal val VERSION = COORDINATES.getProperty("version")
private val DEFAULT_KOTLIN = COORDINATES.getProperty("kotlin")

// ProjectBuilder locates default-imports.txt relative to Gradle's installation beacon.
// The runner snapshots individual JARs, so the original installation layout is lost.
internal fun gradleApiResources(home: File?, version: String, classpath: Collection<File>): List<File> {
    val lib = home?.resolve("lib") ?: return emptyList()
    if (lib.resolve("gradle-installation-beacon-$version.jar") !in classpath) return emptyList()
    return listOfNotNull(lib.resolve("gradle-runtime-api-info-$version.jar").takeIf { it.isFile })
}

/** Compiler internals can change even in a patch release. Never guess the closest artifact. */
internal fun compilerArtifactFor(kotlin: String): String =
    COORDINATES.getProperty("compiler.$kotlin") ?: throw GradleException(
        "mutakt $VERSION supports Kotlin $DEFAULT_KOTLIN and ${COORDINATES.getProperty("kotlin25")}, " +
            "but this project uses Kotlin $kotlin. Use a supported version, or run without -Pmutakt=true.",
    )

/** mutakt 자체 테스트만 쓰는 숨은 Gradle 프로퍼티. 시간 제한에 늘 더하는 여유(밀리초). */
internal const val TIMEOUT_FLOOR_PROPERTY = "mutakt.internal.timeoutFloorMillis"

/** mutakt가 도는 가장 낮은 Gradle. 8.3에 생긴 `Project.getBuildTreePath()`를 씀. */
internal val MINIMUM_GRADLE: GradleVersion = GradleVersion.version("8.3")

/**
 * 이 빌드의 Gradle이 [MINIMUM_GRADLE]보다 낮으면 올릴 버전을 알리는 문장. 낮지 않으면 `null`.
 *
 * 낮은 Gradle에서 변이 빌드는 없는 Gradle API를 부르다 메서드 시그니처 한 줄만 남기고 멈춤. 그 전에 이 문장으로 알림.
 */
internal fun gradleVersionProblem(current: GradleVersion = GradleVersion.current()): String? =
    if (current < MINIMUM_GRADLE) {
        "mutakt $VERSION needs Gradle ${MINIMUM_GRADLE.version} or newer, but this build uses Gradle ${current.version}. " +
            "Update the Gradle wrapper."
    } else {
        null
    }

/**
 * `-Pmutakt=true`로 빌드했는지 여부.
 *
 * 이 값이 `true`일 때만 변이체를 넣어 컴파일함. 평소 빌드와 배포 산출물에 변이체가 섞이지 않게 하려는 것임.
 */
internal val Project.mutantsEnabled: Boolean
    get() = providers.gradleProperty("mutakt").orNull == "true"

/** Kotlin/JVM 모듈인지. 지금은 이런 모듈만 변이함. */
private val Project.isKotlinJvm: Boolean
    get() = plugins.hasPlugin("org.jetbrains.kotlin.jvm")

/** 변이체 목록이 들어가는 디렉터리. */
internal fun Project.catalogDir() = layout.buildDirectory.dir("mutakt/catalog")

internal fun Project.catalogFile() = catalogDir().map { it.file("mutants.tsv") }

private val JUNIT_LAUNCHER_JAR = Regex("""junit-platform-launcher-(.+)\.jar""", RegexOption.IGNORE_CASE)
private val JUNIT_ENGINE_JAR = Regex("""junit-platform-engine-(.+)\.jar""", RegexOption.IGNORE_CASE)

/** Test name filters have their own no-match policy. Framework filters can legitimately select no tests. */
private fun Test.failsOnEmptyDiscovery(): Boolean {
    if (filter.includePatterns.isNotEmpty() || filter.excludePatterns.isNotEmpty() || commandLineTestPatterns(this).isNotEmpty()) {
        return filter.isFailOnNoMatchingTests
    }
    if (GradleVersion.current().baseVersion < GradleVersion.version("9.0")) return false
    val frameworkFilters = when (val framework = options) {
        is JUnitPlatformOptions -> framework.includeTags.isNotEmpty() || framework.excludeTags.isNotEmpty()
        is JUnitOptions -> framework.includeCategories.isNotEmpty() || framework.excludeCategories.isNotEmpty()
        is TestNGOptions -> framework.includeGroups.isNotEmpty() || framework.excludeGroups.isNotEmpty()
        else -> false
    }
    return !frameworkFilters && failOnNoDiscoveredTests.get()
}

/** 원래 Test가 선택한 프레임워크와 엔진·태그를 직접 러너와 태스크 입력에 함께 전달함. */
private fun Test.platformFilterArgs(): List<String> {
    if (options is JUnitOptions) return listOf("--test-framework", "junit4", "--include-engines", "junit-vintage")
    if (options is TestNGOptions) return listOf("--test-framework", "testng", "--include-engines", "testng")
    val platform = options as? JUnitPlatformOptions ?: return emptyList()
    return listOf(
        "--include-tags" to platform.includeTags,
        "--exclude-tags" to platform.excludeTags,
        "--include-engines" to platform.includeEngines,
        "--exclude-engines" to platform.excludeEngines,
    ).filter { (_, values) -> values.isNotEmpty() }.flatMap { (name, values) -> listOf(name, values.joinToString(",")) }
}

/**
 * 테스트 JVM의 인자. 힙 크기가 없으면 Gradle처럼 `-Xmx512m`을 붙임.
 *
 * Gradle은 이 기본값을 테스트 JVM을 띄울 때 붙여서 `allJvmArgs`에는 없음. 빠지면 JVM 기본값(메모리의 1/4)으로 돌아
 * 힙 한도에 기대는 테스트가 `test`와 다르게 판정됨. `maxHeapSize`나 `jvmArgumentProviders`로 준 `-Xmx`는 `allJvmArgs`에
 * 들어 있음.
 *
 * `forkEvery`나 `maxParallelForks`로 클래스를 여러 JVM에 나눠 돌리는 `test`에는 붙이지 않음. 512MB는 클래스 일부만 도는
 * JVM 하나의 한도인데 `mutate`는 모든 클래스를 JVM 하나에서 돌림. 붙이면 `test`는 통과하는 테스트가 기준 실행에서
 * `OutOfMemoryError`로 멈출 수 있음.
 */
private fun Test.jvmArgsWithDefaultHeap(): List<String> {
    val args = hugeMethodJvmArgs(allJvmArgs)
    val splitsClasses = forkEvery > 0 || maxParallelForks > 1
    return if (splitsClasses || args.any { it.startsWith("-Xmx") }) args else args + "-Xmx512m"
}

/** 지워진 JIT 기본값은 앞에 복구함. @인자파일이나 다른 공급자의 명시적인 옵션도 뒤에서 덮어쓸 수 있음. */
private fun hugeMethodJvmArgs(args: List<String>): List<String> =
    if (args.any { it == "-XX:-DontCompileHugeMethods" || it == "-XX:+DontCompileHugeMethods" }) args
    else listOf("-XX:-DontCompileHugeMethods") + args

/**
 * JaCoCo 에이전트인지. JaCoCo 플러그인의 `jacocoagent.jar`와 Kover가 JaCoCo를 쓸 때 꺼내는
 * `jacoco-coverage-agent-<버전>.jar`가 해당함. MutateTask가 output=none으로 바꾸어 런타임 API는 살리고 일반 커버리지
 * 출력은 건드리지 않음. Mockito 같은 다른 에이전트의 인자는 그대로 넘김.
 */
internal fun isJacocoAgent(jvmArg: String): Boolean =
    jvmArg.startsWith("-javaagent:") && javaAgentJar(jvmArg).name.let { it == JACOCO_PLUGIN_AGENT || KOVER_JACOCO_AGENT.matches(it) }

/** JaCoCo 플러그인의 에이전트 jar 이름. 이 jar만 MutateTask가 실행용으로 꺼낸 jar로 바꿈. */
internal const val JACOCO_PLUGIN_AGENT = "jacocoagent.jar"

private val KOVER_JACOCO_AGENT = Regex("""jacoco-coverage-agent-.+\.jar""")
private val KOVER_AGENT = Regex("""kover-jvm-agent-.+\.jar""")

/** JaCoCo·Kover가 넣는 에이전트 인자인지. 그 jar는 빌드 스크립트가 정한 플러그인 버전을 따름. */
internal fun isCoverageAgent(jvmArg: String): Boolean =
    isJacocoAgent(jvmArg) || (jvmArg.startsWith("-javaagent:") && KOVER_AGENT.matches(javaAgentJar(jvmArg).name))

/** `-javaagent:<jar>=<옵션>`의 jar. */
internal fun javaAgentJar(jvmArg: String): File = File(jvmArg.removePrefix("-javaagent:").substringBefore('='))

/**
 * Kover 에이전트 인자(`-javaagent:kover-jvm-agent-<버전>.jar=file:<인자 파일>`)의 인자 파일. Kover 에이전트가 아니면 `null`.
 *
 * 인자 파일의 `report.file=`이 일반 `test`의 커버리지 파일(`build/kover/bin-reports/test.ic`)임. MutateTask가 이 줄만
 * 바꾼 인자 파일을 따로 써서 계측은 그대로 두고 변이 실행의 커버리지는 `mutate`의 임시 디렉터리에 쌓음.
 */
internal fun koverAgentArgsFile(jvmArg: String): File? {
    if (!jvmArg.startsWith("-javaagent:") || !KOVER_AGENT.matches(javaAgentJar(jvmArg).name)) return null
    val options = jvmArg.substringAfter('=', "")
    return if (options.startsWith("file:")) File(options.removePrefix("file:")) else null
}

/**
 * Kover 인자 파일에서 보고서 위치(`report.file=`, `report.append=`)를 뺀 줄. 읽지 못하면 `null`.
 *
 * Kover는 `test`의 JVM 인자를 만들 때 이 파일을 씀. 그래서 JVM 인자를 읽은 바로 뒤에 읽으면 그 인자에 맞는 내용임.
 */
internal fun readKoverAgentOptions(argsFile: File): String? = try {
    argsFile.readLines().filterNot { it.startsWith("report.file=") || it.startsWith("report.append=") }.joinToString("\n")
} catch (e: java.io.IOException) {
    null
}

/**
 * Kover 플러그인이 `test`에 더한 동작인지. Kover는 `doFirst`로 일반 커버리지 파일을 지움.
 *
 * Gradle은 `doFirst`에 넘긴 동작을 내부 클래스(`AbstractTask.TaskActionWrapper`)의 `action` 필드에 감싸 둠. 그 필드를
 * 반사로 읽어 클래스가 Kover 패키지에 있는지 봄. 읽지 못하면 사용자 동작으로 봄.
 */
internal fun isKoverAction(action: Any): Boolean = runCatching {
    var type: Class<*>? = action.javaClass
    while (type != null) {
        val field = type.declaredFields.firstOrNull { it.name == "action" }
        if (field != null) {
            field.isAccessible = true
            return@runCatching field.get(action)?.javaClass?.name?.startsWith("kotlinx.kover.") == true
        }
        type = type.superclass
    }
    false
}.getOrDefault(false)

/**
 * 빌드가 `test`에 넣거나 값을 바꾼 환경 변수. Gradle 프로세스와 값이 같으면 물려받은 것으로 봄.
 *
 * 부모 환경을 구성 캐시 입력으로 읽어, 셸과 같은 값을 명시한 경우도 다음 구성에서 다시 구별함.
 *
 * 값은 Gradle이 테스트 JVM에 넘길 때처럼 `String.valueOf`로 바꿈. Groovy의 `environment 'X', System.getenv('없는 이름')`은
 * `null`을 넣고 `test`의 JVM은 네 글자 `"null"`을 받음.
 */
private fun Test.changedEnvironment(process: Map<String, String>): Map<String, String> {
    return environment.mapValues { "${it.value}" }.filter { (name, value) -> process[name] != value }
}

/**
 * 빌드가 `test`에서 뺀 환경 변수. 구성할 때 Gradle 프로세스에 있던 이름만 가려냄.
 *
 * 셸에 이름이 추가되면 구성을 다시 계산하므로 `environment.clear()`·`setEnvironment(...)`도 그대로 적용됨.
 */
private fun Test.removedEnvironment(process: Map<String, String>): Set<String> = process.keys - environment.keys

/**
 * 테스트 클래스패스에 있는 JUnit Platform 버전. JUnit 5면 1.x, JUnit 6이면 6.x이고, 없으면 `null`.
 *
 * Launcher를 이 버전으로 붙여야 사용자의 테스트 엔진을 띄울 수 있음. Launcher가 이미 있으면 그 버전을 씀.
 * Launcher를 엔진과 다른 버전으로 고정한 프로젝트도 그 선택을 따름. Gradle 9부터는 Launcher를 선언하지 않는
 * 경우가 많아 그때는 엔진 버전을 봄.
 *
 * `test`의 클래스패스는 어느 구성에서 왔는지 알 수 없어 jar 이름으로 읽음. 받지 못한 의존성이 있으면 `null`임. 이 함수는
 * `mutaktRunner`를 해석할 때 불림. 여기서 던지면 빌드 전체가 태스크를 돌리기도 전에 멈춤. 받지 못한 의존성은 이 모듈의
 * `mutate`를 실행할 때 Gradle이 해석 오류로 알림. JUnit이 없다는 안내는 그보다 뒤에 나가서 JUnit을 받지 못한 프로젝트에는
 * 나가지 않음.
 */
private fun Test.junitPlatformVersion(): String? {
    val jarNames = try {
        classpath.map { it.name }
    } catch (e: ResolveException) {
        return null
    }
    fun versionOf(jar: Regex) = jarNames.firstNotNullOfOrNull { jar.matchEntire(it)?.groupValues?.get(1) }
    return versionOf(JUNIT_LAUNCHER_JAR) ?: versionOf(JUNIT_ENGINE_JAR)
}

/**
 * 빌드 하나에서 `mutate`가 한 번에 하나씩만 돌게 하는 자물쇠. 태스크는 쓴다고 선언만 함.
 *
 * 러너는 테스트 JVM 번호(`org.gradle.test.worker`)를 모듈마다 1부터 매김. `--parallel`이나 구성 캐시로 여러 모듈의
 * `mutate`가 함께 돌면 같은 번호로 고른 포트·파일이 부딪침. 이 충돌로 변이체가 잘못 잡히거나 기준 실행이 실패함.
 * 컴파일과 `test`는 이 자물쇠를 쓰지 않아 계속 병렬로 돎.
 *
 * `includeBuild`로 묶인 다른 빌드의 `mutate`와는 함께 돌 수 있음. 동시 사용 수 제한이 빌드마다 따로임.
 */
internal abstract class MutateLock : BuildService<BuildServiceParameters.None>

/**
 * 이번 빌드에서 돌았거나 UP-TO-DATE로 확인된 `mutate`의 결과 파일. 빌드마다 빈 채로 시작함.
 *
 * `mutate`를 `enabled = false`나 `onlyIf`로 건너뛰어도 마무리 태스크인 `mutateSummary`는 돎. 그때 남은 결과 파일은 지난
 * 코드의 판정이라 요약은 여기 있는 결과 파일만 찍음. `--parallel`이면 여러 모듈이 함께 적어서 동시에 써도 되는 집합임.
 */
internal abstract class CurrentReports : BuildService<BuildServiceParameters.None> {
    private val reports = ConcurrentHashMap.newKeySet<File>()

    fun add(report: File) {
        reports += report
    }

    fun remove(report: File) {
        reports -= report
    }

    operator fun contains(report: File) = report in reports
}

/**
 * mutakt보다 나중에 돌게 하는 컴파일러 플러그인의 ID. IR 단계에서 사용자 코드를 고치거나 새 코드를 만드는 플러그인임.
 *
 * 순서를 정하지 않으면 컴파일러는 `plugins {}`에 적은 순서대로 돌림. 이들이 먼저 돌면 복사해 둔 코드에 변이가 빠지거나
 * 복사본마다 따로 들어감. 그러면 소스를 고친 것과 판정이 달라짐. serialization은 `init` 블록·초기값·기본값을 생성 코드에
 * 복사함. power-assert는 먼저 돌리고, 복사한 비교의 소스 위치를 기준으로 같은 변이체 번호를 공유함.
 *
 * 불러오지 않은 플러그인을 가리키는 순서는 컴파일러가 말없이 버림. 그래서 이 플러그인이 없는 프로젝트에도 그대로 넘김.
 */
internal val PLUGINS_AFTER_MUTAKT = listOf(
    "org.jetbrains.kotlinx.serialization",
    "androidx.compose.compiler.plugins.kotlin",
    "org.jetbrains.kotlinx.atomicfu",
    "org.jetbrains.kotlin.parcelize",
)

/**
 * 컴파일러 플러그인 옵션 값을 URL 인코딩함. 컴파일러 플러그인의 `MutaktCommandLineProcessor`가 되돌림.
 *
 * 컴파일러는 `-P` 값을 쉼표에서 나누고 쉼표를 넘길 방법이 없음. 인코딩하지 않으면 빌드 디렉터리나 모듈 경로에 쉼표가
 * 있을 때 변이 빌드만 `Wrong plugin option format`으로 깨짐.
 */
internal fun encodeOptionValue(value: String): String = URLEncoder.encode(value, Charsets.UTF_8)

/** Gradle project paths cannot contain an empty segment, so `::` uniquely identifies an Android variant. */
internal fun Project.mutationModuleId(androidVariant: String? = null): String =
    if (androidVariant == null) buildTreePath else "${buildTreePath.removeSuffix(":")}::$androidVariant"

/**
 * [url]이 [dir] 안을 가리키는 파일 주소인지. 원격 주소와 `null`은 안이 아님.
 *
 * 경로를 정규화해 `..`로 빠져나간 주소를 막음. 문자열이 아니라 디렉터리 단위로 비교해서 `build-old` 같은 옆 디렉터리도 막음.
 */
internal fun isFileInside(url: URI?, dir: File): Boolean = try {
    url != null && File(url).toPath().normalize().startsWith(dir.toPath().normalize())
} catch (e: IllegalArgumentException) {
    // `File(URI)`는 `file:`이 아닌 주소에서, `toPath()`는 경로에 쓸 수 없는 글자에서 던짐.
    false
}

/**
 * mutakt Gradle 플러그인(`io.github.na2te.mutakt`)의 진입점. Gradle 버전과 Kotlin Gradle 플러그인 API를 확인하고
 * [MutaktKotlinSupportPlugin]을 적용함.
 *
 * API는 mutakt가 의존하지 않고 사용자 빌드에 있는 것을 씀. 루트에 mutakt만 `apply false`로 두고 Kotlin 플러그인은 하위
 * 모듈에만 적으면 루트 클래스로더에 올라간 mutakt에서 API가 안 보임. 그때 [MutaktKotlinSupportPlugin]을 바로 불러오면
 * mutakt를 말하지 않는 `NoClassDefFoundError`로 멈춤. 그래서 이 클래스는 Gradle API만 쓰고 그 전에 고칠 곳을 알려 줌.
 */
class MutaktGradlePlugin : Plugin<Project> {
    override fun apply(target: Project) {
        val gradleProblem = gradleVersionProblem()
        if (gradleProblem != null) {
            skipOnOldGradle(target, gradleProblem)
            return
        }
        try {
            Class.forName(
                "org.jetbrains.kotlin.gradle.plugin.KotlinCompilerPluginSupportPlugin",
                false,
                MutaktGradlePlugin::class.java.classLoader,
            )
        } catch (e: ClassNotFoundException) {
            throw GradleException(
                "mutakt cannot see the Kotlin Gradle plugin from ${target.displayName}. " +
                    "Declare the Kotlin plugin in the same plugins { } block as mutakt, or in the root build file, " +
                    "for example kotlin(\"jvm\") version \"$DEFAULT_KOTLIN\" apply false.",
                e,
            )
        }
        target.pluginManager.apply(MutaktKotlinSupportPlugin::class.java)
    }

    /**
     * [MINIMUM_GRADLE]보다 낮은 Gradle에서 mutakt를 건너뜀. 평소 빌드는 mutakt 없이 돌고 [problem]을 경고로 한 번 찍음.
     *
     * 변이 빌드는 바로, `mutate`는 실행할 때 [problem]으로 멈춤. `tasks.named("mutate")`로 설정하는 빌드 스크립트도 돌도록
     * `mutate`는 만들어 둠.
     *
     * `mutakt {}` 확장은 만들지 않음. build-logic(kotlin-dsl)은 확장의 접근자를 그 Gradle에 든 Kotlin으로 컴파일함.
     * 8.1 이하에 든 Kotlin(1.8.10 이하)은 mutakt 클래스의 메타데이터(2.0)를 읽지 못해 평소 빌드도 멈춤.
     * 대신 `mutakt {}` 블록을 적은 빌드 스크립트는 평소 빌드도 그 블록에서 멈춤.
     */
    private fun skipOnOldGradle(project: Project, problem: String) {
        if (project.mutantsEnabled) throw GradleException(problem)
        project.tasks.register("mutate") { task -> task.doFirst { throw GradleException(problem) } }
        // 모듈마다 적용되어도 빌드에 한 번만 찍으려고 루트 프로젝트에 표시를 남김.
        val extra = project.rootProject.extensions.extraProperties
        val warned = "mutaktWarnedAboutOldGradle"
        if (!extra.has(warned)) {
            extra.set(warned, true)
            project.logger.warn("$problem Until then mutakt does nothing.")
        }
    }
}

/**
 * mutakt Gradle 플러그인의 본체. [MutaktGradlePlugin]이 적용함.
 *
 * Kotlin Gradle 플러그인이 제공하는 [KotlinCompilerPluginSupportPlugin]을 구현해, Kotlin 컴파일 태스크에
 * 컴파일러 플러그인 jar와 옵션을 넘김. 지금은 Kotlin/JVM 모듈의 `main` 소스만 변이함.
 */
class MutaktKotlinSupportPlugin : KotlinCompilerPluginSupportPlugin {
    // One instance per project. Read the version when KGP asks for the artifact, after the build
    // script has had a chance to set kotlin.compilerVersion (including our own 2.5 build).
    private var jvmCompilerVersion: Provider<String>? = null

    @OptIn(ExperimentalKotlinGradlePluginApi::class, ExperimentalBuildToolsApi::class)
    override fun apply(target: Project) {
        excludeFromDependencyLocking(target)
        val extension = target.extensions.create("mutakt", MutaktExtension::class.java)
        extension.maxParallelForks.convention(1)
        extension.logCharset.convention("auto")
        extension.snapshotMaxBytes.convention(1L shl 30)
        extension.snapshotMaxFiles.convention(200_000L)
        extension.testExecution.convention("auto")
        extension.failureRepeats.convention(2)
        target.plugins.withId("org.jetbrains.kotlin.jvm") { kotlinPlugin ->
            // 변이를 넣은 코드가 `isMutantActive`를 부르므로 런타임이 필요함.
            if (target.mutantsEnabled) {
                compilerArtifactFor((kotlinPlugin as KotlinBasePlugin).pluginVersion)
                jvmCompilerVersion = target.extensions.getByType(KotlinJvmExtension::class.java).compilerVersion
                createMutantCompilation(target, extension)
            }
            registerMutateTask(target, extension)
        }
        configureAndroidMutation(target) { name, test, variant ->
            registerMutateTask(target, extension, name, test, variant)
        }
        if (target.mutantsEnabled) refusePublishing(target)
        if (target.mutantsEnabled) jitCompileHugeMethodsInTests(target)
        // 지원하지 않는 플랫폼은 변이체 없이 성공했다고 오해하지 않도록 알림.
        // Kotlin/JVM 플러그인이 mutakt보다 나중에 적용될 수 있어(`subprojects {}`, 컨벤션 플러그인) 빌드 스크립트를 다 읽은
        // 뒤에 봄.
        if (target.mutantsEnabled) {
            target.afterEvaluate {
                if (extension.targetProject.isPresent && !target.isKotlinJvm) {
                    throw GradleException("mutakt: targetProject is supported only in Kotlin/JVM consumer projects")
                }
                if (!target.isKotlinJvm && !target.isAndroidModule) {
                    target.logger.warn(
                        "mutakt: ${target.displayName} is not mutated " +
                            "because this module is neither Kotlin/JVM nor a supported Android application/library",
                    )
                    val path = target.path
                    target.rootProject.tasks.matching { it.name == "mutateAggregate" }.configureEach { aggregate ->
                        // A supported project may register the aggregate later, in another plugin classloader.
                        if (aggregate.hasProperty("unsupportedProjects")) {
                            @Suppress("UNCHECKED_CAST")
                            (aggregate.property("unsupportedProjects") as SetProperty<String>).add(path)
                        }
                    }
                }
            }
        }
    }

    /** 테스트를 가진 소비 프로젝트가 직접 의존 모듈의 변이 목록과 테스트 전용 클래스를 선택함. */
    private fun configureMutationTarget(project: Project, extension: MutaktExtension): KotlinCompilation<*>? {
        val path = extension.targetProject.orNull ?: return null
        require(path.startsWith(":")) { "mutakt: targetProject must be an absolute project path, but was $path" }
        val source = project.rootProject.findProject(path)
            ?: throw GradleException("mutakt: targetProject $path must belong to the same build")
        if (source == project) return null
        val dependency = project.configurations.getByName("testRuntimeClasspath").allDependencies
            .filterIsInstance<org.gradle.api.artifacts.ProjectDependency>().any { candidate ->
                // Gradle 8 exposes the project object; newer releases expose its path directly.
                val pathMethod = candidate.javaClass.methods.firstOrNull { it.name == "getPath" && it.parameterCount == 0 }
                val dependencyPath = if (pathMethod != null) pathMethod.invoke(candidate) as String
                else (candidate.javaClass.getMethod("getDependencyProject").invoke(candidate) as Project).path
                dependencyPath == path
            }
        if (!dependency) throw GradleException("mutakt: targetProject $path must be a direct test runtime project dependency of ${project.path}")
        project.evaluationDependsOn(path)
        if (!source.isKotlinJvm || !source.plugins.hasPlugin("io.github.na2te.mutakt")) {
            throw GradleException("mutakt: targetProject $path must apply Kotlin/JVM and io.github.na2te.mutakt")
        }
        val sourceCompilation = source.extensions.getByType(KotlinJvmExtension::class.java).target.compilations.getByName("mutakt")
        val classes = sourceCompilation.output.classesDirs
        val kotlin = project.extensions.getByType(KotlinJvmExtension::class.java)
        // Both test code and the consumer's test-only main compilation may inline dependency code.
        for (name in listOf("test", "mutakt")) {
            val compilation = kotlin.target.compilations.getByName(name)
            compilation.compileDependencyFiles = classes + compilation.compileDependencyFiles
        }
        project.tasks.withType(Test::class.java).configureEach { test -> test.classpath = classes + test.classpath }
        project.tasks.named("mutate", MutateTask::class.java).configure { task ->
            task.catalog.set(source.catalogFile())
            task.scopeModule.set(source.mutationModuleId())
            // 제외 범위와 그 기준은 실제로 변이한 소스 프로젝트의 것임. 소비 프로젝트의 빌드 디렉터리가 아님.
            task.excludedSourceRoots.set(source.layout.buildDirectory.map { listOf(it.asFile.path) })
            task.sourceProjectDir.set(source.projectDir)
            task.dependsOn(sourceCompilation.compileTaskProvider)
            task.description = "Runs this project's tests against mutants in $path (needs -Pmutakt=true)"
        }
        return sourceCompilation
    }

    /** 일반 classes/jar/distribution은 원본을 쓰고, 테스트에만 별도 컴파일한 변이 클래스를 앞세움. */
    private fun createMutantCompilation(project: Project, extension: MutaktExtension) {
        val kotlin = project.extensions.getByType(KotlinJvmExtension::class.java)
        val main = kotlin.target.compilations.getByName("main")
        val mutants = kotlin.target.compilations.create("mutakt")
        mutants.defaultSourceSet.kotlin.setSrcDirs(emptyList<Any>())
        mutants.associateWith(main)
        // 사용자 구성(잠금 대상)에 넣지 않는 전용 구성. 변이 컴파일 라이브러리와 테스트 클래스패스에만 직접 붙임.
        val runtimeConfig = project.configurations.create("mutaktSwitchRuntime").apply {
            isCanBeConsumed = false
        }
        keepOutOfLocks(project, runtimeConfig)
        project.dependencies.add(runtimeConfig.name, "$GROUP:mutakt-runtime:$VERSION")
        val production = main.compileTaskProvider
        mutants.compileDependencyFiles = project.files(production.map { (it as KotlinJvmCompile).libraries }, runtimeConfig)
        mutants.compileTaskProvider.configure { task ->
            task as KotlinJvmCompile
            task.dependsOn(production) // The compiler can restore oversized methods from the production bytecode.
            // The production task's filtered inputs include task-level source/exclude and source producers.
            task.source(main.compileTaskProvider.map { (it as KotlinJvmCompile).sources })
            task.source(main.compileTaskProvider.map { it.javaClass.getMethod("getJavaSources").invoke(it) as FileCollection })
            // targetProject can still prepend its mutation classes to this compilation after evaluation.
            task.libraries.setFrom(project.provider { mutants.compileDependencyFiles })
            task.friendPaths.from(production.map { (it as KotlinJvmCompile).friendPaths })
            task.outputs.dir(project.catalogDir()).withPropertyName("mutaktCatalog")
            val original = main.compileTaskProvider.get().compilerOptions as KotlinJvmCompilerOptions
            val options = task.compilerOptions as KotlinJvmCompilerOptions
            // internal 멤버의 JVM 이름과 컴파일 모드를 원본에 맞춤. test는 원본 ABI로 컴파일됨.
            options.moduleName.set(original.moduleName)
            options.jvmTarget.set(original.jvmTarget)
            options.jvmDefault.set(original.jvmDefault)
            options.javaParameters.set(original.javaParameters)
            options.noJdk.set(original.noJdk)
            options.apiVersion.set(original.apiVersion)
            options.languageVersion.set(original.languageVersion)
            options.optIn.set(original.optIn)
            options.progressiveMode.set(original.progressiveMode)
            options.freeCompilerArgs.addAll(original.freeCompilerArgs)
        }
        project.afterEvaluate {
            // 이 컴파일의 전용 구성은 평소 빌드에 없으므로 잠금 파일에 새 이름을 남기지 않음.
            // 실제 라이브러리 버전은 원본 구성의 해석 결과(잠금 포함)를 따라야 함.
            val originals = mapOf(
                "mutaktCompileClasspath" to "compileClasspath",
                "mutaktRuntimeClasspath" to "runtimeClasspath",
                "kotlinCompilerPluginClasspathMutakt" to "kotlinCompilerPluginClasspathMain",
                "mutaktAnnotationProcessor" to "annotationProcessor",
                "mutaktImplementationDependenciesMetadata" to "implementationDependenciesMetadata",
                "mutaktKotlinScriptDefExtensions" to "kotlinScriptDefExtensions",
            )
            project.configurations.configureEach { configuration ->
                originals[configuration.name]?.let { name ->
                    configuration.resolutionStrategy.deactivateDependencyLocking()
                    val original = project.configurations.getByName(name)
                    if (configuration.isCanBeResolved && original.isCanBeResolved) {
                        configuration.shouldResolveConsistentlyWith(original)
                    }
                }
            }
            project.tasks.withType(Test::class.java).configureEach { test ->
                test.classpath = mutants.output.classesDirs + test.classpath + runtimeConfig
            }
            val tests = kotlin.target.compilations.getByName("test")
            tests.associateWith(mutants)
            // inline 함수는 테스트 컴파일 때 복사되므로 런타임 클래스패스만 바꾸면 변이가 빠짐.
            tests.compileDependencyFiles = mutants.output.classesDirs + tests.compileDependencyFiles
            val source = configureMutationTarget(project, extension)
            configureTestCompilationCopies(project, kotlin, mutants, runtimeConfig, source)
        }
    }

    /**
     * [configuration]을 의존성 잠금에서 뺌. 평가가 끝난 뒤에 끔. 사용자의 `lockAllConfigurations()`는 이미 있는 구성에 바로
     * 잠금을 켜서 그보다 먼저 끄면 도로 켜짐.
     */
    private fun keepOutOfLocks(project: Project, configuration: Configuration) {
        val deactivate = { configuration.resolutionStrategy.deactivateDependencyLocking(); Unit }
        if (project.state.executed) deactivate() else project.afterEvaluate { deactivate() }
    }

    /**
     * mutakt 산출물을 의존성 잠금에서 뺌. 방어용임.
     *
     * 변이 런타임과 컴파일러 플러그인은 잠금을 끈 전용 구성에만 있어 사용자 구성에는 mutakt 산출물이 들어가지 않음.
     * 그래도 `ignoredDependencies`에 더해 둠. Gradle은 잠근 구성을 처음 해석할 때 이 설정을 굳히므로 늦게 적용하면 더할 수
     * 없지만, 그때도 잠금 파일은 같으므로 조용히 넘어감.
     */
    private fun excludeFromDependencyLocking(project: Project) {
        val artifacts = "$GROUP:mutakt-*"
        val ignored = project.dependencyLocking.ignoredDependencies
        try {
            ignored.add(artifacts)
        } catch (e: IllegalStateException) {
            // 늦게 적용해 굳은 뒤라 더할 수 없음. mutakt 산출물은 잠긴 구성에 들어가지 않으므로 알릴 것이 없음.
        }
    }

    /**
     * 변이 빌드에서 외부 Maven·Ivy 배포를 막는 추가 보호. 기본 JAR는 원본이지만 사용자 정의 publication은 변이 출력을 담을 수 있음.
     *
     * 루트 프로젝트의 빌드 디렉터리 안 파일 저장소는 받음. 테스트가 그곳에 먼저 배포하고 읽는 일이 흔함. `mutate`도
     * `test`가 의존하는 배포를 돌려서 막으면 함께 멈춤.
     * `publishToMavenLocal`은 저장소 주소가 없어 늘 막음.
     *
     * 구성 캐시를 다시 쓰는 빌드는 구성 단계를 건너뛰어서 태스크 동작으로 막음. 이 동작도 구성 캐시에 저장되므로 `Project`를 쓰지 않음.
     * 배포 태스크의 저장소는 구성 캐시에 저장되지 않아서 주소를 Provider로 넘겨 그 값을 저장하게 함.
     */
    private fun refusePublishing(project: Project) {
        val buildDir = project.rootProject.layout.buildDirectory
        fun refuseOutsideBuildDir(task: Task, url: Provider<URI>) {
            task.doFirst {
                val dir = buildDir.get().asFile
                if (!isFileInside(url.orNull, dir)) {
                    throw GradleException(
                        "mutakt: refusing to publish because this build has mutakt=true; custom publications may contain " +
                            "test-only mutants. Publish from a build without mutakt=true. It can come from -Pmutakt=true, " +
                            "gradle.properties or ORG_GRADLE_PROJECT_mutakt. Tests can still publish to a file " +
                            "repository inside $dir.",
                    )
                }
            }
        }
        project.tasks.withType(AbstractPublishToMaven::class.java).configureEach { task ->
            refuseOutsideBuildDir(task, project.provider { (task as? PublishToMavenRepository)?.repository?.url })
        }
        project.tasks.withType(PublishToIvyRepository::class.java).configureEach { task ->
            refuseOutsideBuildDir(task, project.provider { task.repository?.url })
        }
    }

    /**
     * 변이 빌드의 모든 `Test` 태스크에 `-XX:-DontCompileHugeMethods`를 넣음. `mutate`의 테스트 JVM도 이 옵션을 받음.
     *
     * 변이를 넣은 메서드는 HotSpot이 JIT 컴파일하지 않는 크기(8000바이트)를 넘기 쉬움. 넘으면 인터프리터로만 돌아 열 배 넘게
     * 느려짐. 그러면 시간 제한이 있는 테스트와 코드의 결과가 바뀜. `mutate`에만 넣으면 `MUTAKT_MUTANT`로 돌린 `test`의 판정이
     * `mutate`와 달라짐.
     *
     * 실행 직전에도 확인해 `jvmArgs = listOf(...)`로 지운 기본값은 앞에 복구함. 뒤에 오는 사용자 인자와 @인자파일,
     * 다른 인자 공급자의 명시적인 값은 그대로 존중함. 실행 시점에 추가하므로 mutate 쪽에도 같은 기본값을 보충함.
     */
    private fun jitCompileHugeMethodsInTests(project: Project) {
        project.tasks.withType(Test::class.java).configureEach { test ->
            test.jvmArgs("-XX:-DontCompileHugeMethods")
            test.doFirst { task ->
                (task as Test).setJvmArgs(hugeMethodJvmArgs(task.jvmArgs.orEmpty()))
            }
        }
    }

    /** `mutate` 태스크를 등록함. 러너는 `mutaktRunner` 구성으로 받아 테스트 클래스패스에 덧붙임. */
    private fun registerMutateTask(
        project: Project,
        extension: MutaktExtension,
        name: String = "mutate",
        testTask: TaskProvider<Test> = project.tasks.named(JavaPlugin.TEST_TASK_NAME, Test::class.java),
        androidVariant: String? = null,
    ) {
        val suffix = androidVariant?.replaceFirstChar(Char::uppercaseChar).orEmpty()
        val outputDir = "mutakt" + (androidVariant?.let { "/$it" } ?: "")
        val runner = project.configurations.create("mutakt${suffix}Runner")
        // 이 모듈의 `mutate`만 쓰는 구성임. 다른 모듈에 노출되면 그 모듈을 평소처럼 컴파일할 때도 Gradle이 이 구성을 살펴서
        // 아래 `withDependencies`까지 돌고, 이 모듈의 테스트 의존성을 해석함.
        runner.isCanBeConsumed = false
        keepOutOfLocks(project, runner)
        project.dependencies.add(runner.name, "$GROUP:mutakt-runner:$VERSION")
        val runtimeName = androidVariant?.let { "${it}UnitTestRuntimeClasspath" }
            ?: project.extensions.getByType(SourceSetContainer::class.java).getByName("test").runtimeClasspathConfigurationName
        val testRuntime = project.configurations.getByName(runtimeName)
        // 기본 testRuntimeClasspath에 버전을 맞추지 않음. `test`가 다른 소스 세트를 가리켜도 기본 소스 세트의 JUnit이
        // 아래에서 실제 클래스패스를 보고 고른 Launcher 버전을 덮어쓰기 때문임. 러너 JVM은 자기 의존성으로 돌고, 테스트 JVM은
        // testClasspath가 runnerClasspath보다 앞에 놓여 사용자가 고른 라이브러리 버전을 씀(MutateTask).
        // `test` 태스크의 설정만 읽음. `testTask.map`으로 읽으면 Gradle이 의존 관계로 보고 `test`부터 돌림.
        val junitVersion = testTask.flatMap { test -> project.provider<String> { test.junitPlatformVersion() } }
        runner.withDependencies { dependencies ->
            // JUnit이 없어도 여기서 멈추지 않음. 변이체나 테스트가 없는 모듈에는 필요 없고, 필요할 때는 `mutate`가 실행 중에 알려 줌.
            junitVersion.orNull?.let { dependencies.add(project.dependencies.create("org.junit.platform:junit-platform-launcher:$it")) }
        }
        // 모듈마다 부르지만 이름이 같으면 처음 등록한 것을 돌려줌. 빌드 안의 모든 `mutate`가 자물쇠 하나를 나눠 씀.
        val lock = project.gradle.sharedServices.registerIfAbsent("mutaktMutateLock", MutateLock::class.java) { spec ->
            spec.maxParallelUsages.set(1)
        }
        // 모듈마다 적은 플러그인 묶음이 다르면 mutakt가 모듈마다 다른 클래스로더에 올라감. 이름이 같으면 다른 클래스로더의
        // 서비스를 받아 형 변환이 실패해서 이름에 클래스로더를 넣음. 자물쇠는 형 변환하지 않고 빌드에 하나여야 해서 그대로 둠.
        val currentReports = project.gradle.sharedServices.registerIfAbsent(
            "mutaktCurrentReports_${CurrentReports::class.java.classLoader.hashCode()}",
            CurrentReports::class.java,
        ) {}
        val reportFile = project.layout.buildDirectory.file("$outputDir/report.tsv")

        val mutate = project.tasks.register(name, MutateTask::class.java) { task ->
            task.group = "verification"
            task.description = "Runs the tests against every mutant (needs -Pmutakt=true)"
            task.usesService(lock)
            task.runnerClasspath.from(runner)
            // `test`가 의존하는 태스크(테스트 데이터 준비 등)를 먼저 돌림. `finalizedBy`는 따르지 않음. 흔히 쓰는
            // `finalizedBy(jacocoTestReport)`까지 따르면 변이 빌드로 커버리지 리포트와 `test`가 돌게 됨.
            task.dependsOn(testTask.flatMap { test -> project.provider<Any> {
                if (task.useGradleTest.get()) listOf(test.classpath, test.testClassesDirs) else test.taskDependencies
            } })
            task.testClasspath.from(testTask.flatMap { test -> project.provider { test.classpath } })
            val home = project.gradle.gradleHomeDir
            val gradleVersion = project.gradle.gradleVersion
            task.testClasspath.from(testTask.flatMap { it.classpath.elements }.map { files ->
                gradleApiResources(home, gradleVersion, files.map { it.asFile })
            })
            task.javaLauncher.convention(testTask.flatMap { it.javaLauncher })
            task.testTargetJava.set(
                project.provider { testRuntime.attributes.getAttribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE) },
            )
            task.testJvmArgs.set(
                testTask.flatMap { test -> project.provider { test.jvmArgsWithDefaultHeap() } },
            )
            // Kover는 JVM 인자를 만들면서 인자 파일을 씀. 같은 값을 읽은 바로 뒤에 읽어 그 인자에 맞는 내용을 얻음.
            task.koverAgentOptions.set(task.testJvmArgs.map { args ->
                args.mapNotNull(::koverAgentArgsFile).mapNotNull { file -> readKoverAgentOptions(file)?.let { file.path to it } }.toMap()
            })
            // 환경 변수는 빌드가 `test`에서 바꾼 것만 구성 단계에 정하고 나머지는 실행할 때 읽음. `test.environment`를
            // 통째로 넘기면 구성 캐시에 그때의 셸 환경이 굳음. 그러면 캐시를 다시 쓰는 빌드의 테스트가 이번 셸의 값을 보지 못함.
            // `environmentVariablesPrefixedBy`는 ValueSource라 구성 캐시가 값 대신 읽는 방법을 저장함.
            task.processEnvironment.set(project.providers.environmentVariablesPrefixedBy(""))
            task.testEnvironment.convention(emptyMap())
            task.removedTestEnvironment.convention(emptySet())
            task.testWorkingDir.set(testTask.flatMap { test -> project.provider { test.workingDir } })
            task.testTimeout.set(testTask.flatMap { it.timeout })
            task.testMaxParallelForks.set(testTask.flatMap { test -> project.provider { test.maxParallelForks } })
            task.testFilterArgs.set(testTask.flatMap { test -> project.provider { test.platformFilterArgs() } })
            // 클래스 목록은 `mutate`가 실행될 때 만듦. 구성 단계에서 만들면 구성 캐시에 그 목록이 굳어, 그 뒤에 컴파일한
            // 테스트 클래스를 놓침.
            task.candidateClassFiles.from(testTask.flatMap { test -> project.provider { test.candidateClassFiles } })
            task.ignoredTestFilterPatterns.set(
                testTask.flatMap { test ->
                    project.provider { test.filter.includePatterns + test.filter.excludePatterns + commandLineTestPatterns(test) }
                },
            )
            task.testForkEvery.set(testTask.flatMap { test -> project.provider { test.forkEvery } })
            task.testTaskEnabled.set(testTask.flatMap { test -> project.provider { test.enabled } })
            task.testDryRun.set(testTask.flatMap { it.dryRun })
            task.failOnEmptyDiscovery.set(testTask.flatMap { test -> project.provider { test.failsOnEmptyDiscovery() } })
            // `test`에 선언한 입력 파일(테스트 데이터 등)이 바뀌면 판정도 바뀔 수 있어 `mutate`의 입력에도 넣음.
            task.inputs.files(testTask.flatMap { test -> project.provider { test.inputs.files } }).withPropertyName("testTaskInputFiles")
            task.maxParallelForks.convention(extension.maxParallelForks)
            task.maxConcurrentTestProcesses.convention(extension.maxConcurrentTestProcesses)
            task.failureRepeats.convention(extension.failureRepeats)
            task.logCharset.convention(extension.logCharset)
            task.ignoredEnvironmentVariables.convention(extension.ignoredEnvironmentVariables)
            task.snapshotMaxBytes.convention(extension.snapshotMaxBytes)
            task.snapshotMaxFiles.convention(extension.snapshotMaxFiles)
            task.timeoutFloorMillis.set(project.providers.gradleProperty(TIMEOUT_FLOOR_PROPERTY).map { value ->
                value.toLongOrNull()?.takeIf { it >= 0 }
                    ?: throw GradleException("mutakt: $TIMEOUT_FLOOR_PROPERTY must be a whole number of milliseconds, 0 or more, but was $value")
            })
            task.gradleUserHome.set(project.gradle.gradleUserHomeDir)
            task.testClassesDirs.from(testTask.flatMap { test -> project.provider { test.testClassesDirs } })
            // `-Pmutakt=true`가 없으면 목록을 비워 둠. 그러면 변이 없는 코드를 돌리는 대신 안내와 함께 실패함.
            if (project.mutantsEnabled) task.catalog.set(project.layout.buildDirectory.file("$outputDir/catalog/mutants.tsv"))
            task.scopeModule.set(project.mutationModuleId(androidVariant))
            task.report.set(reportFile)
            task.notJudged.set(project.layout.buildDirectory.file("$outputDir/not-judged.txt"))
            task.runMetadata.set(project.layout.buildDirectory.file("$outputDir/run-metadata.tsv"))
            task.failureLog.set(project.layout.buildDirectory.file("$outputDir/failures.tsv"))
            task.defaultOutputDirectory.set(project.layout.buildDirectory.dir(outputDir))
            task.reservedCatalogs.from(project.layout.buildDirectory.file("$outputDir/catalog/mutants.tsv"))
            task.reservedCatalogs.from(extension.targetProject.map { target ->
                project.rootProject.findProject(target)?.catalogFile()?.get()?.asFile?.let(::listOf).orEmpty()
            }.orElse(emptyList()))
            task.currentReports.set(currentReports)
            task.excludedSourceRoots.add(project.layout.buildDirectory.map { it.asFile.path })
            androidVariant?.let { task.variant.set(it) }
            task.targetProjectPath.set(extension.targetProject)
            task.projectDir.set(project.projectDir)
            task.rootDir.set(project.rootDir)
            // Gradle only checks reuse for an enabled task whose conditions passed. An executing task
            // withdraws this entry and restores it after successfully publishing its completion marker.
            task.usesService(currentReports)
            task.outputs.upToDateWhen { executed ->
                val mutation = executed as MutateTask
                currentReports.get().add(mutation.report.get().asFile)
                mutation.usesPreviousOutputPaths()
            }
        }
        configureGradleTestExecution(project, mutate, testTask, extension, androidVariant != null)
        project.gradle.projectsEvaluated {
            mutate.configure { it.onlyIf("mutation output ownership") { task -> (task as MutateTask).verifyOutputOwnership() } }
        }
        fun configureEnvironment() {
            // 저장 단계의 늦은 읽기가 아니라 구성 중에 읽음. 뒤에 새로 생긴 변수도 캐시 입력으로 추적함.
            val process = project.providers.environmentVariablesPrefixedBy("").get()
            // test 구성에서 에이전트 등의 의존성을 해석할 수 있으므로 프로젝트 잠금이 있는 동안 태스크를 생성함.
            val configured = testTask.get()
            mutate.configure { task ->
                // 환경 차이만 나중에 읽어 mutate를 먼저 생성해도 사용자의 afterEvaluate 설정까지 반영함.
                task.testEnvironment.set(project.provider { configured.changedEnvironment(process) })
                task.removedTestEnvironment.set(project.provider { configured.removedEnvironment(process) })
            }
        }
        if (project.mutantsEnabled) {
            if (project.state.executed) configureEnvironment() else project.afterEvaluate { configureEnvironment() }
        }
        project.plugins.withId("jacoco") {
            val prepare = project.tasks.register("prepareMutakt${suffix}Jacoco", PrepareJacocoAgent::class.java) { task ->
                task.distribution.from(project.configurations.getByName("jacocoAgent"))
                task.agent.set(project.layout.buildDirectory.file("$outputDir/jacoco/jacocoagent.jar"))
            }
            mutate.configure { task -> task.jacocoAgent.set(prepare.flatMap { it.agent }) }
        }
        // 마무리 태스크(finalizedBy)는 `mutate`가 실패해도 돎. 결과 파일을 `mutate`의 출력에서 받아 `mutate`에 의존하게
        // 함. 그러면 `mutate`가 실패할 때 돌지 않아 남아 있는 지난 결과의 점수를 이번 결과처럼 찍지 않음.
        val summary = project.tasks.register("${name}Summary", MutateSummaryTask::class.java) { task ->
            task.description = "Prints the score of the last mutate run"
            task.report.set(mutate.flatMap { it.report })
            task.notJudged.set(mutate.flatMap { it.notJudged })
            task.runMetadata.set(mutate.flatMap { it.runMetadata })
            task.failureLog.set(mutate.flatMap { it.failureLog })
            task.catalog.set(mutate.flatMap { it.catalog })
            task.scopeModule.set(mutate.flatMap { it.scopeModule })
            task.projectDir.set(project.projectDir)
            task.usesService(currentReports)
            task.onlyIf("mutate ran or was up to date") { executed -> (executed as MutateSummaryTask).report.get().asFile in currentReports.get() }
        }
        mutate.configure { it.finalizedBy(summary) }
        val rootTasks = project.rootProject.tasks
        val aggregate = if (rootTasks.findByName("mutateAggregate") == null) {
            rootTasks.register("mutateAggregate", MutateAggregateTask::class.java) { task ->
                task.group = "verification"
                task.description = "Runs configured mutation tasks and aggregates unique source mutants"
                task.unsupportedProjects.convention(emptySet())
                task.report.set(project.rootProject.layout.buildDirectory.file("mutakt/aggregate/report.tsv"))
                task.taskReport.set(project.rootProject.layout.buildDirectory.file("mutakt/aggregate/tasks.tsv"))
                task.outputs.upToDateWhen { false }
            }
        } else rootTasks.named("mutateAggregate")
        aggregate.configure { task ->
            // Plugin classes may have separate classloaders in different projects. Exchange only Gradle API types.
            @Suppress("UNCHECKED_CAST")
            fun <T : Any> values(name: String) = task.property(name) as org.gradle.api.provider.MapProperty<String, T>
            (task.property("reportFiles") as org.gradle.api.file.ConfigurableFileCollection).from(mutate.flatMap { it.report })
            (task.property("catalogFiles") as org.gradle.api.file.ConfigurableFileCollection).from(
                mutate.flatMap { it.catalog }.map { listOf(it.asFile) }.orElse(emptyList()),
            )
            (task.property("reasonFiles") as org.gradle.api.file.ConfigurableFileCollection).from(mutate.flatMap { it.notJudged })
            val path = if (project.path == ":") ":$name" else "${project.path}:$name"
            val configuredReport = mutate.flatMap { it.report }
            values<String>("reportPaths").put(path, configuredReport.map { it.asFile.path })
            values<String>("catalogPaths").put(path, mutate.flatMap { it.catalog }.map { it.asFile.path }.orElse(""))
            values<String>("metadataPaths").put(path, mutate.flatMap { it.runMetadata }.map { it.asFile.path })
            if (task.hasProperty("failureLogPaths")) values<String>("failureLogPaths").put(path, mutate.flatMap { it.failureLog }.map { it.asFile.path })
            values<String>("reasonPaths").put(path, mutate.flatMap { it.notJudged }.map { it.asFile.path })
            values<Boolean>("current").put(path, currentReports.map { reports -> configuredReport.get().asFile in reports })
            task.usesService(currentReports)
            task.dependsOn(mutate)
        }
    }

    /**
     * 컴파일마다 불림. `test` 소스는 변이하지 않음.
     *
     * Kotlin Multiplatform 모듈의 타깃별 컴파일도 이름이 `main`임. 런타임 의존성은 Kotlin/JVM 모듈에만 붙음. 다른 모듈의
     * 컴파일은 변이한 코드가 부를 `isMutantActive`가 없어 컴파일러 내부 오류로 멈춤.
     */
    override fun isApplicable(kotlinCompilation: KotlinCompilation<*>): Boolean {
        val project = kotlinCompilation.target.project
        return kotlinCompilation.name == "mutakt" && project.mutantsEnabled && project.isKotlinJvm
    }

    override fun getCompilerPluginId() = "dev.mutakt"

    override fun getPluginArtifact() =
        SubpluginArtifact(GROUP, compilerArtifactFor(jvmCompilerVersion?.get() ?: DEFAULT_KOTLIN), VERSION)

    override fun applyToCompilation(kotlinCompilation: KotlinCompilation<*>): Provider<List<SubpluginOption>> {
        val project = kotlinCompilation.target.project
        kotlinCompilation.compileTaskProvider.configure { task ->
            // 증분 컴파일은 바뀐 파일만 컴파일러에 넘김. 그러면 목록이 그 파일들의 변이체로 덮이고 번호도 처음부터
            // 다시 매겨져, 다시 컴파일하지 않은 파일의 변이체와 번호가 겹침. 변이 빌드에서만 끔.
            // 이 설정은 Kotlin Gradle 플러그인 본체의 `AbstractKotlinCompile`에만 있음. mutakt에서는 본체가 안 보일 때가 있어
            // 리플렉션으로 부름. 세터가 없으면 예외로 멈춤. 삼키고 넘어가면 증분 컴파일이 켜진 채 목록이 말없이 틀어짐.
            task.javaClass.getMethod("setIncremental", Boolean::class.javaPrimitiveType).invoke(task, false)
            // `A>B`는 플러그인 A를 B보다 먼저 돌리라는 뜻임.
            task.compilerOptions.freeCompilerArgs.addAll(
                PLUGINS_AFTER_MUTAKT.map { "-Xcompiler-plugin-order=${getCompilerPluginId()}>$it" },
            )
            task.compilerOptions.freeCompilerArgs.add("-Xcompiler-plugin-order=org.jetbrains.kotlin.powerassert>${getCompilerPluginId()}")
        }
        return project.catalogFile().map {
            val originals = project.extensions.getByType(KotlinJvmExtension::class.java).target.compilations.getByName("main").output.classesDirs
            listOf(
                SubpluginOption("enabled", "true"),
                SubpluginOption("catalog", encodeOptionValue(it.asFile.path)),
                // 테스트 JVM 하나에 의존 모듈들의 변이체가 함께 올라가므로 번호에 모듈 경로를 넣음. 이 경로는 `includeBuild`로
                // 묶인 빌드까지 프로젝트마다 다름.
                SubpluginOption("module", encodeOptionValue(project.mutationModuleId())),
                // KSP·kapt·Wire 같은 생성기는 빌드 디렉터리에 소스를 씀. 사용자가 고칠 수 없는 코드라 변이하면 점수만 흐림.
                SubpluginOption("exclude", encodeOptionValue(project.layout.buildDirectory.get().asFile.path)),
            ) + originals.files.map { original -> SubpluginOption("original-classes", encodeOptionValue(original.path)) }
        }
    }
}
