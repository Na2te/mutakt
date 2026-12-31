package dev.mutakt.gradle

import org.gradle.testkit.runner.GradleRunner
import java.io.File
import java.nio.charset.Charset
import java.util.Properties

/**
 * 테스트용 Kotlin/JVM 프로젝트. mutakt를 적용하고 빌드 안 저장소에서 산출물을 받음.
 *
 * @param junit 샘플이 쓰는 JUnit 버전. Launcher는 일부러 선언하지 않음(mutakt가 붙여야 함).
 * @param timeoutFloorMillis 러너의 시간 제한에 더하는 여유. 기본은 부하가 시간 초과 판정을 바꾸지 않을 만큼 넉넉함. `null`이면
 *   설정을 넘기지 않음.
 */
class SampleProject(
    val dir: File,
    private val junit: String = "6.1.3",
    private val published: Boolean = false,
    private val timeoutFloorMillis: Long? = RELAXED_TIMEOUT_FLOOR_MILLIS,
) {
    private val coordinates = Properties().apply {
        SampleProject::class.java.getResourceAsStream("/mutakt.properties")!!.use(::load)
    }
    init {
        val repo = System.getProperty("mutakt.repo").replace('\\', '/')
        File(dir, "settings.gradle.kts").writeText(
            (if (published) """
            pluginManagement {
                repositories {
                    maven(url = uri("file:///$repo"))
                    gradlePluginPortal()
                }
            }
            """.trimIndent() + "\n" else "") + """
            dependencyResolutionManagement {
                repositories {
                    maven(url = uri("file:///$repo"))
                    mavenCentral()
                }
            }
            """.trimIndent(),
        )
        File(dir, "build.gradle.kts").writeText(buildScript())
    }

    /** 하위 모듈 [name]을 만들고 settings에 넣음. [dependsOn]은 `implementation`으로 의존할 다른 하위 모듈. */
    fun module(name: String, vararg dependsOn: String) {
        File(dir, "settings.gradle.kts").appendText("\ninclude(\":$name\")\n")
        source("$name/build.gradle.kts", buildScript(dependsOn.map { "implementation(project(\":$it\"))" }))
    }

    private fun buildScript(dependencies: List<String> = emptyList()) = (
        listOf(
            "plugins {",
            "    kotlin(\"jvm\")" + if (published) " version \"${coordinates.getProperty("kotlin")}\"" else "",
            "    id(\"io.github.na2te.mutakt\")" + if (published) " version \"${coordinates.getProperty("version")}\"" else "",
            "}",
            "dependencies {",
        ) + dependencies.map { "    $it" } + listOf(
            "    testImplementation(platform(\"org.junit:junit-bom:$junit\"))",
            "    testImplementation(\"org.junit.jupiter:junit-jupiter\")",
            "}",
            "tasks.test { useJUnitPlatform() }",
        )
        ).joinToString("\n")

    fun source(path: String, text: String) = File(dir, path).apply {
        parentFile.mkdirs()
        writeText(text.trimIndent())
    }

    fun gradle(vararg args: String) = testKitRunner()
        .withProjectDir(dir)
        .withArguments(*args, *floorArgs(timeoutFloorMillis), "--stacktrace")
        .apply {
            if (published) {
                withConsumerCoverage(dir)
            } else {
                withPluginClasspath()
                if (java.lang.Boolean.getBoolean("mutakt.selfTestKit")) {
                    injectSelfMutation(dir)
                } else {
                    System.getProperty("mutakt.testKitCoverageClasspath")?.let { classpath ->
                        val init = requireNotNull(System.getProperty("mutakt.testKitCoverageInit"))
                        withPluginClasspath(classpath.split(File.pathSeparator).map(::File))
                        withArguments(arguments + listOf("--init-script", init))
                    }
                }
            }
        }
        .forwardOutput()
}

// A frozen test classpath moves the TestKit JAR outside the Gradle installation.
// Set the default before a compatibility test requests a specific version.
internal fun testKitRunner(): GradleRunner = GradleRunner.create().apply {
    System.getProperty("mutakt.testKitGradleHome")?.let { withGradleInstallation(File(it)) }
}

// Consumers load the real JAR (or a deliberate subset of the plugin classpath).
// Preserve their JVM settings, including the tests for a non-UTF-8 default charset.
internal fun GradleRunner.withConsumerCoverage(dir: File): GradleRunner {
    val agent = System.getProperty("mutakt.consumerCoverageAgent") ?: return this
    val init = requireNotNull(System.getProperty("mutakt.consumerCoverageInit"))
    val properties = Properties()
    val file = File(dir, "gradle.properties")
    if (file.isFile) file.inputStream().use(properties::load)
    val jvmArgs = properties.getProperty("org.gradle.jvmargs", "-Xmx512m -XX:MaxMetaspaceSize=384m")
    return withArguments(arguments + listOf("-Dorg.gradle.jvmargs=$jvmArgs \"$agent\"", "--init-script", init))
}

// TestKit metadata describes the ordinary plugin. Use the actual classes selected
// by the outer test worker, including its frozen snapshot when running under mutate.
private fun GradleRunner.injectSelfMutation(dir: File) {
    val plugin = MutaktGradlePlugin::class.java
    val switch = plugin.classLoader.loadClass("dev.mutakt.runtime.MutantSwitch")
    val selected = switch.getMethod("getActiveMutant").invoke(null) as String
    // A reused TestKit daemon must not reuse a class loader whose runtime selected
    // a different startup mutant. The resource makes its classpath distinct by content.
    val marker = File(dir, ".gradle/mutakt-self-classpath").apply { mkdirs() }
    File(marker, "selection.txt").writeText(selected)
    val overlays = listOf(plugin, switch).map { File(it.protectionDomain.codeSource.location.toURI()) }
    withPluginClasspath(overlays + marker + pluginClasspath)
    withArguments(arguments + "-Dmutakt.mutant=$selected")
}

/** 시간 초과를 보지 않는 E2E의 여유. 부하가 판정을 바꾸지 않게 넉넉하게 둠. */
const val RELAXED_TIMEOUT_FLOOR_MILLIS = 600_000L

/** `TIMED_OUT` 판정을 기대하는 E2E의 여유. 시나리오가 영원히 막혀서 이 정도면 늘 시간을 넘김. */
const val TIMEOUT_TEST_FLOOR_MILLIS = 60_000L

/** 바쁜 PC를 흉내 내는 E2E의 여유. 제한이 기준 실행 시간에 비례해 서야 시나리오가 짧아짐. 기본 여유(10분)를 쓰면 제한이 10분 이상이 됨. */
const val BUSY_TEST_FLOOR_MILLIS = 10_000L

/** 숨은 여유 설정을 Gradle 인자로 바꿈. `null`이면 아무것도 넘기지 않음. */
internal fun floorArgs(millis: Long?) = listOfNotNull(millis?.let { "-P$TIMEOUT_FLOOR_PROPERTY=$it" }).toTypedArray()

/**
 * [SampleProject.gradle]의 출력에 보이는 [text]. 이 JVM의 기본 인코딩에 없는 글자는 `?`가 됨.
 *
 * TestKit의 Gradle은 이 JVM의 기본 인코딩으로 돌아서 러너가 그 인코딩으로 출력하고, TestKit도 그 인코딩으로 읽음.
 * 이 저장소를 JDK 18 이상으로 빌드하면 UTF-8이라 그대로임. JDK 17로 빌드하면 플랫폼 인코딩(한국어 Windows는
 * MS949)이라 é·😀이 `?`가 됨. Gradle을 JDK 17로 돌리는 사용자의 콘솔도 같음.
 */
fun shownByGradle(text: String): String = String(text.toByteArray(Charset.defaultCharset()), Charset.defaultCharset())
