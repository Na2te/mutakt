package dev.mutakt.gradle

import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class CompilerWiringTest {
    @Test
    fun `mutants are compiled in only when requested`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        val catalog = File(dir, "build/mutakt/catalog/mutants.tsv")

        sample.gradle("compileKotlin").build()
        assertFalse(catalog.exists())

        sample.gradle("compileKotlin", "-Pmutakt=true").build()
        assertEquals(3, catalog.readLines().size, catalog.readText())

        sample.gradle("compileKotlin").build()
        assertFalse(catalog.exists())
    }

    @Test
    fun `a mutated compile after a plain one comes from the build cache`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        val catalog = File(dir, "build/mutakt/catalog/mutants.tsv")
        sample.gradle("compileKotlin", "-Pmutakt=true", "--build-cache").build()
        sample.gradle("compileKotlin", "--build-cache").build()

        val result = sample.gradle("compileKotlin", "-Pmutakt=true", "--build-cache").build()

        assertEquals(TaskOutcome.FROM_CACHE, result.task(":compileKotlin")?.outcome, result.output)
        // 캐시에서 꺼낸 클래스의 변이체 목록도 함께 복원됨.
        assertEquals(3, catalog.readLines().size, catalog.readText())
    }

    @Test
    fun `changing one file keeps every file's mutants with distinct ids`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/A.kt", "fun a(x: Int) = x > 0")
        sample.source("src/main/kotlin/B.kt", "fun b(x: Int) = x < 10")
        val catalog = File(dir, "build/mutakt/catalog/mutants.tsv")
        sample.gradle("compileKotlin", "-Pmutakt=true").build()

        sample.source("src/main/kotlin/B.kt", "fun b(x: Int) = x < 20")
        sample.gradle("compileKotlin", "-Pmutakt=true").build()

        val rows = catalog.readLines().drop(1).map { it.split('\t') }
        assertEquals(listOf("A.kt", "A.kt", "B.kt", "B.kt"), rows.map { File(it[2]).name }.sorted())
        assertEquals(4, rows.map { it[0] }.toSet().size, catalog.readText())
    }
}
