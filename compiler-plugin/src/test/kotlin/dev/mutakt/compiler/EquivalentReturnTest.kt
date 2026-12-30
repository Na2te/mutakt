package dev.mutakt.compiler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** 정상으로 끝나는 모든 길에서 이미 그 상수를 돌려주는 반환에는 반환 변이체를 만들지 않는지 봄. */
class EquivalentReturnTest {
    @Test
    fun unreachableAlternativesCannotChangeTheOnlyReturnValue(@TempDir dir: File) {
        val source = """
            fun always(x: Boolean) = true || x
            fun never(x: Boolean) = false && x
            fun folded() = (1 + 2 == 3) || (7 / 0 > 0)
            fun variable(x: Boolean) = false || x
            fun live(x: Boolean) = if (x) true else false
            fun direct(x: Boolean) = if (true) true else x
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val edits = MutantCatalog.read(catalog)
        fun returns(line: Int) = edits.filter { it.line == line && it.operator.endsWith("Return") }
            .map { it.operator }.sorted()
        assertEquals(listOf("FalseReturn"), returns(1))
        assertEquals(listOf("TrueReturn"), returns(2))
        assertEquals(listOf("FalseReturn"), returns(3))
        assertEquals(listOf("FalseReturn", "TrueReturn"), returns(4))
        assertEquals(listOf("FalseReturn", "TrueReturn"), returns(5))
        assertEquals(listOf("FalseReturn"), returns(6))
        assertEquals(true, loader.call("folded"))
        for (x in listOf(true, false)) {
            assertEquals(true, loader.call("always", x))
            assertEquals(false, loader.call("never", x))
            assertEquals(x, loader.call("variable", x))
            assertEquals(x, loader.call("live", x))
            assertEquals(true, loader.call("direct", x))
        }
    }

    @Test
    fun `casts of null skip NullReturn while casts of unknown values still evaluate and can change`(@TempDir dir: File) {
        val source = """
            fun literal(unused: Any?): String? = null as String?
            fun empty(x: Nothing?): String? = x as? String
            fun nested(x: Nothing?): String? = (x as Any?) as String?
            fun checked(x: Any?): String? = x as String?
            fun safe(x: Any?): String? = x as? String
        """.trimIndent()
        val edits = mapOf(
            ("checked" to "NullReturn") to "fun checked_NullReturn(x: Any?): String? = run { x as String?; null }",
            ("safe" to "NullReturn") to "fun safe_NullReturn(x: Any?): String? = run { x as? String; null }",
        )
        val values = listOf(null, "text", 42)
        assertMatchesHandEdits(
            dir, source, edits,
            mapOf("literal" to values, "empty" to listOf(null), "nested" to listOf(null), "checked" to values, "safe" to values),
        )
    }

    @Test
    fun `returns that only complete with the constant get no return mutant and the rest match the hand edit`(@TempDir dir: File) {
        // `Nothing`으로 끝나는 갈래(`error`·`throw`·`TODO`·`Nothing` 함수)는 따지지 않음. `both`는 `false`로도 끝나 둘 다 남음.
        // `zeroOrFail`의 `x < 0`은 `x == 0` 뒤라 `x <= 0`과 같아 ConditionalBoundary가 없음.
        val source = """
            fun fail(m: String): Nothing = throw IllegalStateException(m)
            fun positive(x: Int): Boolean = if (x > 0) true else error("neg")
            fun rethrow(x: Int): Boolean = try { if (x > 0) true else throw IllegalStateException() } catch (e: IllegalStateException) { throw IllegalArgumentException(e) }
            fun zeroOrFail(x: Int): Int = when { x == 0 -> 0; x < 0 -> fail("n"); else -> throw IllegalArgumentException() }
            fun nullOrThrow(x: Int): String? = if (x > 0) null else TODO()
            fun both(c: Boolean): Boolean = if (c) true else false
        """.trimIndent()
        val rethrowBody = "try { if (x > 0) true else throw IllegalStateException() } catch (e: IllegalStateException) { throw IllegalArgumentException(e) }"
        val edits = mapOf(
            ("positive" to "NegateComparison") to """fun positive_NegateComparison(x: Int): Boolean = if (x <= 0) true else error("neg")""",
            ("positive" to "ConditionalBoundary") to """fun positive_ConditionalBoundary(x: Int): Boolean = if (x >= 0) true else error("neg")""",
            ("positive" to "FalseReturn") to """fun positive_FalseReturn(x: Int): Boolean = run { if (x > 0) true else error("neg"); false }""",
            ("rethrow" to "NegateComparison") to
                "fun rethrow_NegateComparison(x: Int): Boolean = ${rethrowBody.replace("x > 0", "x <= 0")}",
            ("rethrow" to "ConditionalBoundary") to
                "fun rethrow_ConditionalBoundary(x: Int): Boolean = ${rethrowBody.replace("x > 0", "x >= 0")}",
            ("rethrow" to "FalseReturn") to "fun rethrow_FalseReturn(x: Int): Boolean = run { $rethrowBody; false }",
            ("zeroOrFail" to "NegateEquality") to
                """fun zeroOrFail_NegateEquality(x: Int): Int = when { x != 0 -> 0; x < 0 -> fail("n"); else -> throw IllegalArgumentException() }""",
            ("zeroOrFail" to "NegateComparison") to
                """fun zeroOrFail_NegateComparison(x: Int): Int = when { x == 0 -> 0; x >= 0 -> fail("n"); else -> throw IllegalArgumentException() }""",
            ("nullOrThrow" to "NegateComparison") to "fun nullOrThrow_NegateComparison(x: Int): String? = if (x <= 0) null else TODO()",
            ("nullOrThrow" to "ConditionalBoundary") to "fun nullOrThrow_ConditionalBoundary(x: Int): String? = if (x >= 0) null else TODO()",
            ("both" to "TrueReturn") to "fun both_TrueReturn(c: Boolean): Boolean = run { if (c) true else false; true }",
            ("both" to "FalseReturn") to "fun both_FalseReturn(c: Boolean): Boolean = run { if (c) true else false; false }",
        )
        val ints = listOf(-1, 0, 1)
        assertMatchesHandEdits(
            dir, source, edits,
            mapOf("positive" to ints, "rethrow" to ints, "zeroOrFail" to ints, "nullOrThrow" to ints, "both" to listOf(true, false)),
        )
    }
}
