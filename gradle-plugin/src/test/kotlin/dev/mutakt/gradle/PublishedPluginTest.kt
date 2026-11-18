package dev.mutakt.gradle

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Properties

/** 사용자가 `plugins {}`에 적을 mutakt 버전과 Kotlin 버전. 빌드가 `mutakt.properties`에 넣어 줌. */
private val COORDINATES = Properties().apply {
    PublishedPluginTest::class.java.getResourceAsStream("/mutakt.properties")!!.use(::load)
}

/**
 * 빌드 안 저장소에 publish한 mutakt를 사용자처럼 ID와 버전으로 받아 `mutate`가 도는지 봄.
 *
 * [SampleProject.gradle]은 쓰지 않음. TestKit이 이 빌드의 클래스를 바로 올려서 플러그인을 publish하지 않아도 통과함.
 */
class PublishedPluginTest {
    @Test
    fun `a project taking mutakt by id and version from a repository runs mutate`(@TempDir dir: File) {
        val repo = System.getProperty("mutakt.repo").replace('\\', '/')
        val sample = SampleProject(dir)
        sample.source(
            "settings.gradle.kts",
            """
            pluginManagement {
                repositories {
                    maven(url = uri("file:///$repo"))
                    gradlePluginPortal()
                }
            }
            dependencyResolutionManagement {
                repositories {
                    maven(url = uri("file:///$repo"))
                    mavenCentral()
                }
            }
            """,
        )
        sample.source(
            "build.gradle.kts",
            """
            plugins {
                kotlin("jvm") version "${COORDINATES.getProperty("kotlin")}"
                id("io.github.na2te.mutakt") version "${COORDINATES.getProperty("version")}"
            }
            dependencies {
                testImplementation(platform("org.junit:junit-bom:6.1.3"))
                testImplementation("org.junit.jupiter:junit-jupiter")
            }
            tasks.test { useJUnitPlatform() }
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
            .withArguments("mutate", "-Pmutakt=true", *floorArgs(RELAXED_TIMEOUT_FLOOR_MILLIS), "--stacktrace")
            .forwardOutput()
            .build()

        val statuses = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] }
        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), statuses)
    }

    @Test
    fun `modules that load mutakt in different class loaders each print their score`(@TempDir dir: File) {
        val repo = System.getProperty("mutakt.repo").replace('\\', '/')
        val kotlin = COORDINATES.getProperty("kotlin")
        val sample = SampleProject(dir)
        sample.source(
            "settings.gradle.kts",
            """
            pluginManagement {
                repositories {
                    maven(url = uri("file:///$repo"))
                    gradlePluginPortal()
                }
            }
            dependencyResolutionManagement {
                repositories {
                    maven(url = uri("file:///$repo"))
                    mavenCentral()
                }
            }
            include(":a", ":b")
            """,
        )
        // 루트에는 플러그인을 적지 않음. 모듈마다 버전과 함께 적은 플러그인 묶음이 달라(`b`만 serialization) Gradle이
        // mutakt를 모듈마다 다른 클래스로더에 올림. `SampleProject.gradle`은 모든 모듈이 클래스로더 하나를 나눠 써서 못 봄.
        sample.source("build.gradle.kts", "")
        for ((module, extraPlugin) in listOf("a" to "", "b" to "kotlin(\"plugin.serialization\") version \"$kotlin\"")) {
            sample.source(
                "$module/build.gradle.kts",
                """
                plugins {
                    kotlin("jvm") version "$kotlin"
                    $extraPlugin
                    id("io.github.na2te.mutakt") version "${COORDINATES.getProperty("version")}"
                }
                dependencies {
                    testImplementation(platform("org.junit:junit-bom:6.1.3"))
                    testImplementation("org.junit.jupiter:junit-jupiter")
                }
                tasks.test { useJUnitPlatform() }
                """,
            )
            sample.source("$module/src/main/kotlin/Zero.kt", "fun isZero(x: Int) = x == 0")
            sample.source(
                "$module/src/test/kotlin/ZeroTest.kt",
                """
                import org.junit.jupiter.api.Assertions.assertTrue
                import org.junit.jupiter.api.Test

                class ZeroTest {
                    @Test fun zero() = assertTrue(isZero(0))
                }
                """,
            )
        }

        val result = GradleRunner.create()
            .withProjectDir(dir)
            .withArguments("mutate", "-Pmutakt=true", *floorArgs(RELAXED_TIMEOUT_FLOOR_MILLIS), "--stacktrace")
            .forwardOutput()
            .build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":a:mutate")?.outcome, result.output)
        assertEquals(TaskOutcome.SUCCESS, result.task(":b:mutate")?.outcome, result.output)
        // 두 모듈의 요약이 각자 점수를 찍음.
        assertEquals(2, result.output.lines().count { "score 66%" in it }, result.output)
    }
}
