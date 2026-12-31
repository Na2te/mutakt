package dev.mutakt.gradle

import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Properties

/** mutakt를 만든 Kotlin 버전. build-logic이 같은 버전의 Kotlin 플러그인을 받음. */
private val KOTLIN = Properties()
    .apply { GradleCompatibilityTest::class.java.getResourceAsStream("/mutakt.properties")!!.use(::load) }
    .getProperty("kotlin")

/** mutakt 플러그인의 클래스·리소스와 런타임 의존성. 배포한 플러그인을 받는 build-logic이 얻는 것과 같음. */
private val MUTAKT_PLUGIN = System.getProperty("mutakt.plugin")
    .split(File.pathSeparator)
    .filter { File(it).exists() }
    .joinToString { "\"${it.replace('\\', '/')}\"" }

/**
 * 지원하는 가장 낮은 Gradle([MINIMUM_GRADLE])에서 컨벤션 플러그인으로 적용한 mutakt가 도는지 봄.
 *
 * build-logic의 kotlin-dsl은 Gradle에 든 Kotlin(8.3은 1.9.0)으로 mutakt를 읽어 컴파일함. mutakt를 그 Kotlin이 못 읽는
 * 형식으로 내거나 더 새 kotlin-stdlib을 의존성으로 끌고 오면 여기서 멈춤. 그 Gradle에 없는 API를 불러도 멈춤.
 */
class GradleCompatibilityTest {
    @Test
    fun `a convention plugin applying mutakt works on the oldest supported Gradle`(@TempDir dir: File) {
        val jdk17 = System.getProperty("mutakt.jdk17")
        // Gradle 8.3은 JDK 21에서 돌지 못함.
        assumeTrue(jdk17 != null, "needs a JDK 17 on this machine")
        val sample = SampleProject(dir)
        sample.source("gradle.properties", "org.gradle.java.home=${jdk17.replace('\\', '/')}")
        // pluginManagement {}는 settings 맨 앞에 와야 함.
        val settings = File(dir, "settings.gradle.kts")
        settings.writeText("pluginManagement { includeBuild(\"build-logic\") }\n" + settings.readText())
        sample.source("build-logic/settings.gradle.kts", "dependencyResolutionManagement { repositories { mavenCentral() } }")
        sample.source(
            "build-logic/build.gradle.kts",
            """
            plugins { `kotlin-dsl` }
            dependencies {
                implementation("org.jetbrains.kotlin:kotlin-gradle-plugin:$KOTLIN")
                implementation(files($MUTAKT_PLUGIN))
            }
            """,
        )
        sample.source(
            "build-logic/src/main/kotlin/conv.gradle.kts",
            """
            plugins {
                id("org.jetbrains.kotlin.jvm")
                id("io.github.na2te.mutakt")
            }
            """,
        )
        sample.source(
            "build.gradle.kts",
            """
            plugins { id("conv") }
            tasks.test { useJUnitPlatform() }
            dependencies {
                testImplementation(platform("org.junit:junit-bom:6.1.3"))
                testImplementation("org.junit.jupiter:junit-jupiter")
            }
            """,
        )
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class AgeTest {
                @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )

        GradleRunner.create()
            .withProjectDir(dir)
            .withGradleVersion(MINIMUM_GRADLE.version)
            .withArguments("mutate", "-Pmutakt=true", *floorArgs(RELAXED_TIMEOUT_FLOOR_MILLIS), "--stacktrace")
            .withConsumerCoverage(dir)
            .forwardOutput()
            .build()

        val statuses = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] }
        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), statuses)
    }
}
