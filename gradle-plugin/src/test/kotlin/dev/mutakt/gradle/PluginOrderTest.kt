package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** `plugins {}`에서 사용자 코드를 복사하는 IR 플러그인을 mutakt보다 먼저 적어도 변이체와 판정이 그대로인지 봄. */
class PluginOrderTest {
    @Test
    fun `power assert baseline diagnostics are identical to an ordinary build`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").writeText("""
            plugins {
                kotlin("jvm")
                kotlin("plugin.power-assert")
                id("io.github.na2te.mutakt")
            }
            @OptIn(org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class)
            powerAssert {
                functions.set(listOf("kotlin.require"))
                compilationFilter.set(org.jetbrains.kotlin.powerassert.gradle.PowerAssertCompilationFilter.ALL)
            }
            dependencies {
                testImplementation(platform("org.junit:junit-bom:6.1.3"))
                testImplementation("org.junit.jupiter:junit-jupiter")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            }
            tasks.test {
                useJUnitPlatform()
                systemProperty("capture", providers.gradleProperty("capture").getOrElse("false"))
            }
        """.trimIndent())
        sample.source("src/main/kotlin/Check.kt", "fun validate(x: Int, y: Int) = require(x > 0 && y == 1 || x < -5)")
        sample.source("src/test/kotlin/CheckTest.kt", """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.Assertions.assertEquals
            import java.io.File
            class CheckTest {
                @Test fun message() {
                    val actual = runCatching { validate(-1, 2) }.exceptionOrNull()?.message ?: "no failure"
                    if (System.getProperty("capture") == "true") File("expected.txt").writeText(actual)
                    else assertEquals(File("expected.txt").readText(), actual)
                }
            }
        """)
        sample.gradle("test", "-Pcapture=true").build()
        sample.gradle("mutate", "-Pmutakt=true").build()
        assertEquals(5, File(dir, "build/mutakt/report.tsv").readLines().size)
    }

    @Test
    fun `serialization applied before mutakt gives the verdicts of a mutated source`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").writeText(
            """
            plugins {
                kotlin("jvm")
                kotlin("plugin.serialization")
                id("io.github.na2te.mutakt")
            }
            dependencies {
                implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.12.0")
                testImplementation(platform("org.junit:junit-bom:6.1.3"))
                testImplementation("org.junit.jupiter:junit-jupiter")
            }
            tasks.test { useJUnitPlatform() }
            """.trimIndent(),
        )
        // serialization은 `init` 블록을 역직렬화 생성자에, 기본값을 직렬화 코드에 복사함.
        sample.source(
            "src/main/kotlin/Model.kt",
            """
            import kotlinx.serialization.Serializable

            @Serializable
            class Guard(val n: Int) {
                init { require(n >= 0) }
            }

            @Serializable
            class Flag(val a: Int = 1, val on: Boolean = a > 0)
            """,
        )
        sample.source(
            "src/test/kotlin/ModelTest.kt",
            """
            import kotlinx.serialization.encodeToString
            import kotlinx.serialization.json.Json
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.assertThrows

            class ModelTest {
                @Test fun zero() { Json.decodeFromString<Guard>("{\"n\":0}") }
                @Test fun negative() {
                    assertThrows<IllegalArgumentException> { Json.decodeFromString<Guard>("{\"n\":-1}") }
                }
                @Test fun defaultLeftOut() = assertEquals("{}", Json.encodeToString(Flag()))
            }
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        // Guard는 역직렬화만으로 잡힘. Flag는 기본값과 그 복사본이 함께 바뀌어 기본값을 빼고 쓴 `{}`가 그대로임.
        val statuses = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] }
        assertEquals(listOf("KILLED", "KILLED", "SURVIVED", "SURVIVED"), statuses)
    }

    @Test
    fun `power-assert applied before mutakt does not duplicate the mutants of a comparison`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").writeText(
            """
            plugins {
                kotlin("jvm")
                kotlin("plugin.power-assert")
                id("io.github.na2te.mutakt")
            }
            @OptIn(org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class)
            powerAssert {
                functions.set(listOf("kotlin.require"))
                compilationFilter.set(org.jetbrains.kotlin.powerassert.gradle.PowerAssertCompilationFilter.ALL)
            }
            """.trimIndent(),
        )
        // power-assert는 `||`의 오른쪽 식을 갈래마다 복사함. 복사본마다 변이하면 `x < -5`의 변이체가 두 벌 생김.
        // `&&`·`||`는 power-assert가 값을 기록하는 식으로 풀어 써서 ReplaceLogical의 대상이 아님.
        sample.source("src/main/kotlin/Check.kt", "fun validate(x: Int, y: Int) = require(x > 0 && y == 1 || x < -5)")

        sample.gradle("compileMutaktKotlin", "-Pmutakt=true").build()

        val catalog = File(dir, "build/mutakt/catalog/mutants.tsv")
        assertEquals(
            listOf(
                "NegateComparison", "ConditionalBoundary", // x > 0
                "NegateEquality", // y == 1
                "NegateComparison", "ConditionalBoundary", // x < -5
            ),
            catalog.readLines().drop(1).map { it.split('\t')[1] },
            catalog.readText(),
        )
    }
}
