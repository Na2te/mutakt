package dev.mutakt.gradle

import org.gradle.testkit.runner.GradleRunner
import java.io.File

/** A throwaway Kotlin/JVM build that applies mutakt and resolves it from the in-build repository. */
class SampleProject(val dir: File) {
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
                id("dev.mutakt")
            }
            dependencies {
                testImplementation(kotlin("test"))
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
