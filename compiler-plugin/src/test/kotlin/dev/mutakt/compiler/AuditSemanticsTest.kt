package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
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
        // `nullable`의 키 하나만 `!=`로 바꾼 직접 편집본. 대상은 원래의 `String?` 타입 그대로임.
        val keys = listOf("Kind.FIRST.name" to 1, "Kind.SECOND.name" to 2, "Kind.THIRD.name" to 3, "null" to 0)
        val oracle = keys.indices.joinToString("\n") { flipped ->
            val branches = keys.mapIndexed { i, (key, result) -> "s ${if (i == flipped) "!=" else "=="} $key -> $result" }
            "fun nullableFlip$flipped(s: String?) = when { ${branches.joinToString("; ")}; else -> 4 }"
        }
        val regular = compile(source + "\n" + oracle, enabled = false)
        val catalog = File(dir, "mutants.tsv")
        val mutated = compile(source, catalog)

        assertEquals("NPE", regular.call("classify"))
        assertEquals(regular.call("classify"), mutated.call("classify"))
        assertEquals(regular.call("nullable", null), mutated.call("nullable", null))
        assertEquals(regular.call("nullable", "SECOND"), mutated.call("nullable", "SECOND"))
        assertEquals(regular.call("small", null), mutated.call("small", null))
        // `Kind.X.name`은 String switch의 실제 키라 `classify`(5~7행)는 키마다, `nullable`(12행)은 세 이름과 `null`이 하나씩,
        // 두 값만 비교하는 `small`(14행)은 키 둘을 변이함. Int를 돌려주는 `nullable`·`small`은 반환값 변이체도 받음.
        // `classify`는 Any를 돌려줘 받지 않음.
        val mutants = MutantCatalog.read(catalog)
        assertEquals(
            mapOf(
                ("NegateEquality" to 5) to 1, ("NegateEquality" to 6) to 1, ("NegateEquality" to 7) to 1,
                ("ZeroReturn" to 11) to 1, ("NegateEquality" to 12) to 4, ("NegateEquality" to 14) to 2, ("ZeroReturn" to 14) to 1,
            ),
            mutants.groupingBy { it.operator to it.line }.eachCount(),
        )
        try {
            // 널이 든 non-null String은 switch가 `hashCode()`에서 NPE를 내므로 어떤 키 ID를 켜도 원래처럼 NPE임.
            for (site in mutants.filter { it.line in 5..7 }) {
                activeMutant = site.id
                assertEquals("NPE", mutated.call("classify"), site.toString())
            }
            // 이름 셋과 `null` 키마다, 원래 정적 타입으로 그 키만 뒤집은 값과 같음.
            val inputs = listOf(null, "FIRST", "SECOND", "THIRD", "other")
            for ((flipped, site) in mutants.filter { it.line == 12 }.sortedBy { it.column }.withIndex()) {
                activeMutant = site.id
                for (input in inputs) {
                    assertEquals(regular.call("nullableFlip$flipped", input), mutated.call("nullable", input), "key $flipped $input")
                }
            }
        } finally {
            activeMutant = NO_MUTANT
        }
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
