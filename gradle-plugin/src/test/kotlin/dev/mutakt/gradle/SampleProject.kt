package dev.mutakt.gradle

import org.gradle.testkit.runner.GradleRunner
import java.io.File
import java.nio.charset.Charset
import java.util.Properties

/**
 * 테스트용 Kotlin/JVM 프로젝트. mutakt를 적용하고 빌드 안 저장소에서 산출물을 받음.
 *
 * @param junit 샘플이 쓰는 JUnit 버전. Launcher는 일부러 선언하지 않음(mutakt가 붙여야 함).
 */
class SampleProject(val dir: File, private val junit: String = "6.1.3", private val published: Boolean = false) {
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

    fun gradle(vararg args: String) = GradleRunner.create()
        .withProjectDir(dir)
        .apply { if (!published) withPluginClasspath() }
        .withArguments(*args, "--stacktrace")
        .forwardOutput()
}

/**
 * [SampleProject.gradle]의 출력에 보이는 [text]. 이 JVM의 기본 인코딩에 없는 글자는 `?`가 됨.
 *
 * TestKit의 Gradle은 이 JVM의 기본 인코딩으로 돌아서 러너가 그 인코딩으로 출력하고, TestKit도 그 인코딩으로 읽음.
 * 이 저장소를 JDK 18 이상으로 빌드하면 UTF-8이라 그대로임. JDK 17로 빌드하면 플랫폼 인코딩(한국어 Windows는
 * MS949)이라 é·😀이 `?`가 됨. Gradle을 JDK 17로 돌리는 사용자의 콘솔도 같음.
 */
fun shownByGradle(text: String): String = String(text.toByteArray(Charset.defaultCharset()), Charset.defaultCharset())
