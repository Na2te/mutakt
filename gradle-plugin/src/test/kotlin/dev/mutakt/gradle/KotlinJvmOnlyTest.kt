package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** mutakt가 Kotlin/JVM 모듈만 변이하고 나머지 모듈은 경고 한 번과 함께 평소처럼 컴파일하는지 봄. */
class KotlinJvmOnlyTest {
    private fun notMutated(path: String) =
        "mutakt: project '$path' is not mutated because this module is neither Kotlin/JVM nor a supported Android application/library"

    private fun warnings(output: String) = output.lines().filter { "is not mutated" in it }

    @Test
    fun `a Kotlin Multiplatform module compiles without mutants and does not stop mutate`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.module("core")
        sample.source(
            "core/build.gradle.kts",
            """
            plugins {
                kotlin("multiplatform")
                id("io.github.na2te.mutakt")
            }
            kotlin { jvm() }
            """,
        )
        sample.source("core/src/commonMain/kotlin/Adult.kt", "fun isAdult(age: Int) = age >= 18")
        sample.module("app", "core")
        sample.source(
            "app/src/main/kotlin/Ticket.kt",
            """fun ticket(age: Int) = if (isAdult(age)) "adult" else if (age < 6) "free" else "child"""",
        )
        sample.source(
            "app/src/test/kotlin/TicketTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Test

            class TicketTest {
                @Test fun child() = assertEquals("child", ticket(10))
            }
            """,
        )

        val output = sample.gradle("mutate", "-Pmutakt=true").build().output

        assertEquals(2, File(dir, "app/build/mutakt/report.tsv").readLines().size)
        assertFalse(File(dir, "core/build/mutakt").exists())
        assertEquals(listOf(notMutated(":core")), warnings(output))
    }

    @Test
    fun `a module without the Kotlin JVM plugin gets the warning only in a mutated build`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.module("lib")
        // Android 모듈 대신 씀. CI에는 Android SDK가 없고, 경고는 Kotlin/JVM 플러그인이 있는지만 봄.
        sample.source(
            "lib/build.gradle.kts",
            """
            plugins {
                `java-library`
                id("io.github.na2te.mutakt")
            }
            """,
        )

        assertEquals(emptyList<String>(), warnings(sample.gradle("help").build().output))
        assertEquals(listOf(notMutated(":lib")), warnings(sample.gradle("help", "-Pmutakt=true").build().output))
    }

    @Test
    fun `aggregate shows unsupported modules after configuration cache reuse`(@TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        sample.module("lib")
        sample.source("lib/build.gradle.kts", """
            plugins {
                `java-library`
                id("io.github.na2te.mutakt")
            }
        """)
        sample.source("src/main/kotlin/Feature.kt", "fun feature() = true")
        sample.source("src/test/kotlin/FeatureTest.kt", """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            class FeatureTest { @Test fun enabled() = assertTrue(feature()) }
        """)

        val args = arrayOf("mutateAggregate", "-Pmutakt=true", "--configuration-cache")
        val first = sample.gradle(*args).build()
        val reused = sample.gradle(*args).build()
        assertTrue("Configuration cache entry reused" in reused.output, reused.output)
        for (run in listOf(first, reused)) {
            val scope = run.output.lineSequence().filter { "aggregate scope" in it }.toList()
            assertEquals(listOf("mutakt: aggregate scope excludes unsupported project :lib"), scope)
            assertTrue("aggregate 1 unique mutants, 0 unjudged, 0 unresolved, 0 skipped tasks, score 100%" in run.output, run.output)
        }
        val tasks = File(dir, "build/mutakt/aggregate/tasks.tsv").readLines().drop(1)
        assertEquals(listOf(":mutate"), tasks.map { it.substringBefore('\t') })
    }

    @Test
    fun `a Kotlin JVM module that applies mutakt first is still mutated, without the warning`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        // `subprojects {}`나 컨벤션 플러그인으로 적용하면 mutakt가 Kotlin 플러그인보다 먼저 적용됨.
        sample.source(
            "build.gradle.kts",
            """
            plugins {
                id("io.github.na2te.mutakt")
                kotlin("jvm")
            }
            """,
        )
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")

        val output = sample.gradle("compileMutaktKotlin", "-Pmutakt=true").build().output

        val catalog = File(dir, "build/mutakt/catalog/mutants.tsv")
        assertEquals(5, catalog.readLines().size, catalog.readText())
        assertEquals(emptyList<String>(), warnings(output))
    }
}
