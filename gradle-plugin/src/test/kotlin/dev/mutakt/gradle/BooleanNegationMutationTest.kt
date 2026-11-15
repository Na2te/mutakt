package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class BooleanNegationMutationTest {
    @Test
    fun `explicit negation mutants are killed and survive`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Negation.kt", "fun covered(a: Boolean) = !a\nfun uncovered(a: Boolean) = !a")
        sample.source("src/test/kotlin/NegationTest.kt", """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.Assertions.assertTrue
            class NegationTest { @Test fun negate() { assertTrue(covered(false)) } }
        """)
        sample.gradle("mutate", "-Pmutakt=true").build()
        val rows = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t') }
        assertEquals(List(2) { listOf("RemoveBooleanNegation", "TrueReturn", "FalseReturn") }.flatten(), rows.map { it[1] })
        assertEquals(listOf("KILLED", "SURVIVED", "KILLED", "SURVIVED", "SURVIVED", "SURVIVED"), rows.map { it[4] })
    }
}
