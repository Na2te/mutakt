package dev.mutakt.gradle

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
