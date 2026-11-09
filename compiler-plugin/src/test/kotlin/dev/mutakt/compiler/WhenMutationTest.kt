package dev.mutakt.compiler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** `when (x)`의 `x == 값` 중 JVM 백엔드가 switch 등으로 바꿔 쓰는 것만 빼고, 나머지 비교는 변이하는지 봄. */
class WhenMutationTest {
    @Test
    fun `only branch checks the backend rewrites lose their mutants`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        compile(
            """
            enum class E { A, B }
            const val BASE = 10
            fun values(x: Int) = when (x) { 1 -> "a"; 2, 3 -> "b"; else -> "c" }
            fun folded(x: Int) = when (x) { BASE + 1 -> "a"; BASE + 2 -> "b"; else -> "c" }
            fun chars(c: Char) = when (c) { 'a' -> 1; 'b' -> 2; else -> 3 }
            fun unsigned(u: UInt) = when (u) { 1u -> "a"; 2u -> "b"; else -> "c" }
            fun strings(s: String?) = when (s) { "a" -> 1; "b" -> 2; "c" -> 3; null -> 4; else -> 5 }
            fun entries(e: E?) = when (e) { E.A -> 1; null -> 2; else -> 3 }
            fun longs(x: Long) = when (x) { 1L -> "a"; 2L -> "b"; else -> "c" }
            fun doubles(d: Double) = when (d) { 1.0 -> "a"; else -> "b" }
            fun variable(x: Int, limit: Int) = when (x) { 1 -> "a"; 2 -> "b"; limit -> "c"; else -> "d" }
            fun named(x: Int) = when (val y = x) { 1 -> "a"; 2 -> "b"; else -> if (y == 5) "c" else "d" }
            fun guarded(x: Int, flag: Int) = when (x) { 1 if flag == 2 -> "a"; else if flag == 3 -> "b"; else -> "c" }
            fun booleans(x: Boolean, a: Int, b: Int) = when (x) { (a == b) -> 1; else -> 2 }
            fun noSubject(x: Int) = when { x == 1 -> "a"; else -> "b" }
            fun empty(x: Int) { when (x) {}; when {} }
            """.trimIndent(),
            catalog,
        )

        val mutantsPerLine = MutantCatalog.read(catalog).groupingBy { it.line }.eachCount()
        // 3~8행은 백엔드가 switch나 `ordinal()` 비교로 바꿔 변이체가 없음. 9~14행은 평소 빌드도 if 사슬이라 모두 변이함.
        assertEquals(mapOf(9 to 2, 10 to 1, 11 to 3, 12 to 1, 13 to 3, 14 to 2, 15 to 1), mutantsPerLine)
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
