package dev.mutakt.compiler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** `when (x)`가 분기마다 만드는 `x == 값`은 변이하지 않고, 사용자가 쓴 비교만 변이하는지 봄. */
class WhenMutationTest {
    @Test
    fun `a when with a subject gets no mutants, comparisons the user wrote still do`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        compile(
            """
            enum class E { A, B }
            fun values(x: Int) = when (x) { 1 -> "a"; 2, 3 -> "b"; else -> "c" }
            fun entries(e: E) = when (e) { E.A -> 1; E.B -> 2 }
            fun doubles(d: Double) = when (d) { 1.0 -> "a"; else -> "b" }
            fun named(x: Int) = when (val y = x) { 1 -> "a"; else -> if (y == 5) "b" else "c" }
            fun guarded(x: Int, flag: Int) = when (x) { 1 if flag == 2 -> "a"; else if flag == 3 -> "b"; else -> "c" }
            fun booleans(x: Boolean, a: Int, b: Int) = when (x) { (a == b) -> 1; else -> 2 }
            fun noSubject(x: Int) = when { x == 1 -> "a"; else -> "b" }
            fun empty(x: Int) { when (x) {}; when {} }
            """.trimIndent(),
            catalog,
        )

        val mutantsPerLine = MutantCatalog.read(catalog).groupingBy { it.line }.eachCount()
        // 남는 것은 사용자가 쓴 `y == 5`, guard의 `flag == 2`·`flag == 3`, 값 자리의 `a == b`, 대상 없는 `when`의 `x == 1`.
        assertEquals(mapOf(5 to 1, 6 to 2, 7 to 1, 8 to 1), mutantsPerLine)
    }

    @Test
    fun `a null enum subject throws like the regular build`() {
        val loader = compile(
            """
            enum class E { A, B, C }
            @Suppress("UNCHECKED_CAST") fun <T> nul(): T = null as T
            fun pick(): Any = try {
                when (nul<E>()) { E.A -> 1; E.B -> 2; else -> 3 }
            } catch (e: NullPointerException) {
                "NPE"
            }
            """,
        )

        // 평소 빌드는 enum `when`을 `ordinal()`로 고르는 switch로 만들어 널에서 NPE가 남. if 사슬이 되면 `else`로 빠짐.
        assertEquals("NPE", loader.call("pick"))
    }
}
