package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class LogicalMutationTest {
    @Test
    fun `logical operator mutants are killed and survive`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        // `&&` 쪽은 한쪽만 참인 경우를 확인해 잡힘. `||` 쪽은 둘 다 참인 경우만 확인해 `&&`로 바꿔도 살아남음.
        sample.source("src/main/kotlin/Logic.kt", "fun both(a: Boolean, b: Boolean) = a && b\nfun either(a: Boolean, b: Boolean) = a || b")
        sample.source("src/test/kotlin/LogicTest.kt", """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.Assertions.assertFalse
            import org.junit.jupiter.api.Assertions.assertTrue
            class LogicTest {
                @Test fun both() { assertFalse(both(true, false)) }
                @Test fun either() { assertTrue(either(true, true)) }
            }
        """)
        sample.gradle("mutate", "-Pmutakt=true").build()
        val rows = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t') }
        assertEquals(List(2) { listOf("ReplaceLogical", "TrueReturn", "FalseReturn") }.flatten(), rows.map { it[1] })
        assertEquals(listOf("KILLED", "KILLED", "SURVIVED", "SURVIVED", "SURVIVED", "KILLED"), rows.map { it[4] })
    }
}
