package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class UnitCallMutationTest {
    @Test
    fun `Unit call removal is killed by side effect assertions and survives without coverage`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Calls.kt", """
            var called = false
            fun mark() { called = true }
            fun covered() { mark() }
            fun uncovered() { mark() }
        """)
        sample.source("src/test/kotlin/CallsTest.kt", """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.Assertions.assertTrue
            class CallsTest { @Test fun sideEffect() { covered(); assertTrue(called) } }
        """)
        sample.gradle("mutate", "-Pmutakt=true").build()
        val rows = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t') }
        assertEquals(List(2) { "RemoveUnitCall" }, rows.map { it[1] })
        assertEquals(listOf("KILLED", "SURVIVED"), rows.map { it[4] })
    }
}
