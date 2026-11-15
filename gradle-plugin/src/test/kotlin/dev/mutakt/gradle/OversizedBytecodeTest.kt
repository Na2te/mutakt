package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class OversizedBytecodeTest {
    @Test
    fun `a large external inline body falls back to original bytecode without losing other mutants`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "settings.gradle.kts").appendText("\ninclude(\":helpers\")\n")
        sample.source("helpers/build.gradle.kts", "plugins { kotlin(\"jvm\") }")
        sample.source("helpers/src/main/kotlin/Expanded.kt", """
            @Suppress("NOTHING_TO_INLINE")
            inline fun expanded(x: Int): Int {
                var total = 0
                ${(0 until 9000).joinToString("\n") { "total += x" }}
                return total
            }
        """)
        File(dir, "build.gradle.kts").appendText("\ndependencies { implementation(project(\":helpers\")) }\n" +
            "kotlin { compilerOptions { freeCompilerArgs.add(\"-Xbackend-threads=2\") } }\n")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("src/main/kotlin/Big.kt", """
            fun big(x: Int): Int {
                var total = expanded(x)
                ${(0 until 180).joinToString("\n") { "if (x < $it) total++" }}
                return total
            }
        """)
        sample.source("src/main/kotlin/OtherBig.kt", File(dir, "src/main/kotlin/Big.kt").readText()
            .replace("fun big(", "fun otherBig(").replace("total++", "total += 2"))
        sample.source("src/test/kotlin/AgeTest.kt", """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Assertions.assertTrue
            class AgeTest {
                @Test fun adult() = assertTrue(isAdult(30))
                @Test fun large() { assertEquals(18177, big(2)); assertEquals(18354, otherBig(2)) }
            }
        """)
        val result = sample.gradle("mutate", "-Pmutakt=true").build()
        assertTrue("JVM method BigKt.big" in result.output && "left unmutated" in result.output, result.output)
        assertTrue("JVM method OtherBigKt.otherBig" in result.output, result.output)
        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] })
    }
}
