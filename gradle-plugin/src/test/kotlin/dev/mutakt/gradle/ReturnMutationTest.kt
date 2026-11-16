package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ReturnMutationTest {
    @Test
    fun `return value mutants are killed and survive`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        // 참을 기대하는 경우만 확인해 `true`로 바꾼 변이체는 살아남음. 크기는 0이 아닌 값을 확인해 잡힘. `label`은 확인하지
        // 않아 `null`로 바꿔도 살아남음.
        sample.source("src/main/kotlin/Returns.kt", """
            fun flag(b: Boolean): Boolean = b
            fun size(xs: List<Int>): Int = xs.size
            fun label(s: String?): String? = s?.trim()
        """.trimIndent())
        sample.source("src/test/kotlin/ReturnsTest.kt", """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Assertions.assertTrue
            class ReturnsTest {
                @Test fun flag() { assertTrue(flag(true)) }
                @Test fun size() { assertEquals(2, size(listOf(1, 2))) }
            }
        """)
        sample.gradle("mutate", "-Pmutakt=true").build()
        val rows = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t') }
        assertEquals(listOf("TrueReturn", "FalseReturn", "ZeroReturn", "NullReturn"), rows.map { it[1] })
        assertEquals(listOf("SURVIVED", "KILLED", "KILLED", "SURVIVED"), rows.map { it[4] })
    }
}
