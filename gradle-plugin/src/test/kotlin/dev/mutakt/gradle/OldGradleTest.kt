package dev.mutakt.gradle

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Properties

/** 사용자가 `plugins {}`에 적을 mutakt 버전과 Kotlin 버전. 빌드가 `mutakt.properties`에 넣어 줌. */
private val COORDINATES = Properties().apply {
    OldGradleTest::class.java.getResourceAsStream("/mutakt.properties")!!.use(::load)
}

/**
 * [MINIMUM_GRADLE]보다 낮은 Gradle 중 그 Gradle에 든 Kotlin(1.8.10)이 mutakt 클래스의 메타데이터(2.0)를 읽지 못하는 가장
 * 새 Gradle. 8.2에 든 Kotlin(1.8.20)부터는 읽음.
 */
private const val OLD_GRADLE = "8.1.1"

/**
 * [MINIMUM_GRADLE]보다 낮은 Gradle에서 mutakt를 적용한 빌드를 봄.
 *
 * mutakt와 Kotlin 플러그인을 사용자처럼 ID와 버전으로 받음. 그래야 Gradle이 Kotlin 플러그인에서 그 Gradle용 변형을 고름.
 * TestKit이 넣어 주는 Kotlin 플러그인은 이 빌드의 Gradle에 맞춘 변형임.
 */
class OldGradleTest {
    @Test
    fun `an older Gradle runs regular builds without mutakt and stops mutated ones`(@TempDir dir: File) {
        val jdk17 = System.getProperty("mutakt.jdk17")
        // OLD_GRADLE은 JDK 21에서 돌지 못함.
        assumeTrue(jdk17 != null, "needs a JDK 17 on this machine")
        val repo = System.getProperty("mutakt.repo").replace('\\', '/')
        val version = COORDINATES.getProperty("version")
        val sample = SampleProject(dir)
        sample.source("gradle.properties", "org.gradle.java.home=${jdk17.replace('\\', '/')}")
        sample.source(
            "settings.gradle.kts",
            """
            pluginManagement {
                repositories {
                    maven(url = uri("file:///$repo"))
                    gradlePluginPortal()
                }
            }
            dependencyResolutionManagement { repositories { mavenCentral() } }
            """,
        )
        sample.source(
            "build.gradle.kts",
            """
            plugins {
                kotlin("jvm") version "${COORDINATES.getProperty("kotlin")}" apply false
                id("io.github.na2te.mutakt") version "$version" apply false
            }
            """,
        )
        sample.module("a")
        sample.module("b")
        // README의 예처럼 빌드 스크립트가 mutate를 설정함. mutakt가 mutate를 만들어 두지 않으면 평소 빌드도 여기서 멈춤.
        File(dir, "b/build.gradle.kts").appendText("\ntasks.named(\"mutate\") { enabled = false }\n")

        val regular = gradle(dir, "build").build()
        // 모듈 둘에 적용해도 경고는 한 번임.
        assertEquals(1, regular.output.lines().count { "needs Gradle 8.3 or newer" in it }, regular.output)

        val problem = "mutakt $version needs Gradle 8.3 or newer, but this build uses Gradle $OLD_GRADLE. " +
            "Update the Gradle wrapper."
        val mutated = gradle(dir, "build", "-Pmutakt=true").buildAndFail()
        assertTrue(problem in mutated.output, mutated.output)
        val mutate = gradle(dir, "mutate").buildAndFail()
        assertEquals(TaskOutcome.FAILED, mutate.task(":a:mutate")?.outcome, mutate.output)
        // 경고 줄에도 같은 문장이 있음. Gradle은 실패 사유를 `> `를 붙여 찍음.
        assertTrue("> $problem" in mutate.output, mutate.output)
    }

    /**
     * build-logic(kotlin-dsl)은 mutakt가 더한 것의 접근자를 그 Gradle에 든 Kotlin으로 컴파일함. 접근자가 그 Kotlin이
     * 읽지 못하는 mutakt 클래스를 가리키면 평소 빌드도 멈춤.
     */
    @Test
    fun `a convention plugin applying mutakt still builds on an older Gradle`(@TempDir dir: File) {
        val jdk17 = System.getProperty("mutakt.jdk17")
        assumeTrue(jdk17 != null, "needs a JDK 17 on this machine")
        val repo = System.getProperty("mutakt.repo").replace('\\', '/')
        val sample = SampleProject(dir)
        sample.source("gradle.properties", "org.gradle.java.home=${jdk17.replace('\\', '/')}")
        // build-logic의 의존성은 이 빌드가 pluginManagement의 저장소에서 받음.
        sample.source(
            "settings.gradle.kts",
            """
            pluginManagement {
                includeBuild("build-logic")
                repositories {
                    maven(url = uri("file:///$repo"))
                    gradlePluginPortal()
                }
            }
            dependencyResolutionManagement { repositories { mavenCentral() } }
            """,
        )
        sample.source(
            "build-logic/settings.gradle.kts",
            "dependencyResolutionManagement { repositories { maven(url = uri(\"file:///$repo\")); mavenCentral() } }",
        )
        sample.source(
            "build-logic/build.gradle.kts",
            """
            plugins { `kotlin-dsl` }
            dependencies {
                implementation("org.jetbrains.kotlin:kotlin-gradle-plugin:${COORDINATES.getProperty("kotlin")}")
                implementation("io.github.na2te:mutakt-gradle-plugin:${COORDINATES.getProperty("version")}")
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
        sample.source("build.gradle.kts", "plugins { id(\"conv\") }")

        gradle(dir, "build").build()
    }

    private fun gradle(dir: File, vararg args: String) = GradleRunner.create()
        .withProjectDir(dir)
        .withGradleVersion(OLD_GRADLE)
        .withArguments(*args, *floorArgs(RELAXED_TIMEOUT_FLOOR_MILLIS), "--stacktrace")
        .withConsumerCoverage(dir)
        .forwardOutput()
}
