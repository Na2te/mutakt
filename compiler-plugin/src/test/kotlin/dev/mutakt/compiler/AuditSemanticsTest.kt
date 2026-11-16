package dev.mutakt.compiler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File

class AuditSemanticsTest {
    @Test
    fun `enum names in String when preserve the regular build's null behavior`(@TempDir dir: File) {
        val source = """
            import dev.mutakt.compiler.JavaStrings
            enum class Kind { FIRST, SECOND, THIRD }
            fun classify(): Any = try {
                when (JavaStrings.lyingNotNull()) {
                    Kind.FIRST.name -> 1
                    Kind.SECOND.name -> 2
                    Kind.THIRD.name -> 3
                    else -> 4
                }
            } catch (e: NullPointerException) { "NPE" }
            fun nullable(s: String?) = when (s) {
                Kind.FIRST.name -> 1; Kind.SECOND.name -> 2; Kind.THIRD.name -> 3; null -> 0; else -> 4
            }
            fun small(s: String?) = when (s) { Kind.FIRST.name -> 1; Kind.SECOND.name -> 2; else -> 3 }
        """.trimIndent()
        val regular = compile(source, enabled = false)
        val catalog = File(dir, "mutants.tsv")
        val mutated = compile(source, catalog)

        assertEquals("NPE", regular.call("classify"))
        assertEquals(regular.call("classify"), mutated.call("classify"))
        assertEquals(regular.call("nullable", null), mutated.call("nullable", null))
        assertEquals(regular.call("nullable", "SECOND"), mutated.call("nullable", "SECOND"))
        assertEquals(regular.call("small", null), mutated.call("small", null))
        // 두 값만 비교하는 nullable String when은 switch가 아니므로 비교 둘의 변이를 유지함. Int를 돌려주는 `nullable`·
        // `small`은 반환값 변이체도 받음. `classify`는 Any를 돌려줘 받지 않음.
        assertEquals(
            listOf("ZeroReturn" to 11, "NegateEquality" to 14, "NegateEquality" to 14, "ZeroReturn" to 14),
            MutantCatalog.read(catalog).map { it.operator to it.line },
        )
    }

    @Test
    fun `NullMarked generic floating operands throw before evaluating the right operand`() {
        val source = """
            import dev.mutakt.compiler.NullMarkedNumbers
            val log = StringBuilder()
            fun nextDouble(): Double { log.append("R"); return 1.0 }
            fun nextFloat(): Float { log.append("R"); return 1f }
            fun observe(action: () -> Boolean): String {
                log.clear()
                val result = try { action() } catch (e: NullPointerException) { "NPE" }
                return log.toString() + result
            }
            fun doubles() = observe { NullMarkedNumbers.doubles().any { it == nextDouble() } }
            fun floats() = observe { NullMarkedNumbers.floats().any { it != nextFloat() } }
            fun boxed() = observe { NullMarkedNumbers.doubles().any { (it as Any?) == nextDouble() } }
            fun nullable() = observe { NullMarkedNumbers.nullableDoubles().any { it == nextDouble() } }
        """.trimIndent()
        val regular = compile(source, enabled = false)
        val mutated = compile(source)

        for (function in listOf("doubles", "floats")) {
            assertEquals("NPE", regular.call(function), function)
            assertEquals(regular.call(function), mutated.call(function), function)
        }
        for (function in listOf("boxed", "nullable")) {
            assertEquals("Rfalse", regular.call(function), function)
            assertEquals(regular.call(function), mutated.call(function), function)
        }
    }

    @Test
    fun `folded constants do not make four hundred comparisons lose their mutants`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val output = StringBuilder()
        // Arithmetic is now a mutation point; bitwise constants still fold without adding mutants.
        val folded = List(30) { "1" }.joinToString(" or ")
        val source = "fun count(x: Int): Int { var c = 0\n" +
            (0 until 400).joinToString("\n") { "if (x < $it) c = c xor ($folded)" } + "\nreturn c }"
        val loader = compile(source, catalog, output = output)

        assertEquals(0, loader.call("count", 5))
        // 비교마다 둘, 마지막 `return c`에 반환값 변이체 하나.
        assertEquals(
            List(400) { listOf("NegateComparison", "ConditionalBoundary") }.flatten() + "ZeroReturn",
            MutantCatalog.read(catalog).map { it.operator },
        )
        assertFalse("not mutated" in output, "$output")
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `an inline function copying a lambda repeatedly does not create an oversized method`(forwarded: Boolean, @TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val output = StringBuilder()
        val source = "inline fun repeatEight(block: () -> Unit) { ${List(8) { "block()" }.joinToString("; ")} }\n" +
            "inline fun forward(block: () -> Unit) = repeatEight(block)\n" +
            "fun count(x: Int): Int { var c = 0\n${if (forwarded) "forward" else "repeatEight"} {\n" +
            (0 until 400).joinToString("\n") { "if (x < $it) c++" } + "\n}\nreturn c }"
        val loader = compile(source, catalog, output = output)

        assertEquals(394 * 8, loader.call("count", 5))
        assertTrue("function count not mutated" in output, "$output")
        assertEquals(emptyList<Mutant>(), MutantCatalog.read(catalog))
    }
}
