package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** mutakt가 Kotlin/JVM 모듈만 변이하고 나머지 모듈은 평소처럼 컴파일하는지 봄. */
class KotlinJvmOnlyTest {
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

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(2, File(dir, "app/build/mutakt/report.tsv").readLines().size)
        assertFalse(File(dir, "core/build/mutakt").exists())
    }

    @Test
    fun `a Kotlin JVM module that applies mutakt first is still mutated`(@TempDir dir: File) {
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

        sample.gradle("compileKotlin", "-Pmutakt=true").build()

        val catalog = File(dir, "build/mutakt/catalog/mutants.tsv")
        assertEquals(3, catalog.readLines().size, catalog.readText())
    }
}
