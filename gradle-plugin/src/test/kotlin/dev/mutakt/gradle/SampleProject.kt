package dev.mutakt.gradle

import org.gradle.testkit.runner.GradleRunner
import java.io.File

/**
 * 테스트용 Kotlin/JVM 프로젝트. mutakt를 적용하고 빌드 안 저장소에서 산출물을 받음.
 *
 * @param junit 샘플이 쓰는 JUnit 버전. Launcher는 일부러 선언하지 않음(mutakt가 붙여야 함).
 */
class SampleProject(val dir: File, junit: String = "6.1.3") {
    init {
        val repo = System.getProperty("mutakt.repo").replace('\\', '/')
        File(dir, "settings.gradle.kts").writeText(
            """
            dependencyResolutionManagement {
                repositories {
                    maven(url = uri("file:///$repo"))
                    mavenCentral()
                }
            }
            """.trimIndent(),
        )
        File(dir, "build.gradle.kts").writeText(
            """
            plugins {
                kotlin("jvm")
                id("io.github.na2te.mutakt")
            }
            dependencies {
                testImplementation(platform("org.junit:junit-bom:$junit"))
                testImplementation("org.junit.jupiter:junit-jupiter")
            }
            tasks.test { useJUnitPlatform() }
            """.trimIndent(),
        )
    }

    fun source(path: String, text: String) = File(dir, path).apply {
        parentFile.mkdirs()
        writeText(text.trimIndent())
    }

    fun gradle(vararg args: String) = GradleRunner.create()
        .withProjectDir(dir)
        .withPluginClasspath()
        .withArguments(*args, "--stacktrace")
        .forwardOutput()
}
