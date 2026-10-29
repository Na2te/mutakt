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
}
