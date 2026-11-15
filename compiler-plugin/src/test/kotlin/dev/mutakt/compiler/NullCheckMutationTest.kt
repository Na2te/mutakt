package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** `?.`·`?:`의 널 검사는 컴파일러가 만든 코드라 변이하지 않고, 사용자가 쓴 비교만 변이하는지 봄. */
class NullCheckMutationTest {
    @AfterEach
    fun reset() {
        activeMutant = NO_MUTANT
    }

    @Test
    fun `null checks the compiler writes for safe calls and elvis get no mutants`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        compile(
            """
            class Box(var v: Int)
            fun safe(value: String?) = value?.length
            fun elvis(value: String?) = value?.length ?: 0
            fun elvisOnly(value: Int?) = value ?: 0
            fun chain(value: List<String>?) = value?.firstOrNull()?.length
            fun letCall(x: Int?) = x?.let { it + 1 }
            fun safeInvoke(f: (() -> Int)?) = f?.invoke()
            fun safeAssign(b: Box?) { b?.v = 1 }
            fun elvisReturn(x: Int?): Int { val y = x ?: return 0; return y }
            fun template(x: Int?) = "${'$'}{x?.plus(1)}"
            fun incNullable(b: Box?) { b?.v = (b?.v ?: 0) + 1 }
            fun arrayGet(a: IntArray?) = a?.get(0)
            suspend fun suspending(x: Int?) = x?.plus(1)
            """.trimIndent(),
            catalog,
        )

        val mutants = MutantCatalog.read(catalog)
        // 널 검사의 변이체는 없음. 사용자가 쓴 `+ 1`·`plus(1)`과, 함수가 돌려주는 `Int?`(NullReturn)·`Int`(ZeroReturn)만
        // 변이함. `elvisReturn`의 `return 0`은 상수 0이라 빠짐.
        assertEquals(
            listOf(2 to "NullReturn", 3 to "ZeroReturn", 4 to "ZeroReturn", 5 to "NullReturn", 6 to "ReplaceArithmetic",
                6 to "NullReturn", 7 to "NullReturn", 9 to "ZeroReturn", 10 to "ReplaceArithmetic", 11 to "ReplaceArithmetic",
                12 to "NullReturn", 13 to "ReplaceArithmetic", 13 to "NullReturn"),
            mutants.map { it.line to it.operator },
        )
    }

    @Test
    fun `comparisons the user wrote are still mutated, also next to safe calls`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(
            """
            fun explicitNull(x: Int?) = x == null
            fun explicitNotNull(x: Int?) = x != null
            fun safeThenEquals(x: String?) = x?.length == 1
            fun insideElvis(a: Int, b: Int?) = (if (a > 0) b else null) ?: 0
            fun whenValue(x: Int) = when (x) { 1 -> "a"; else -> "b" }
            fun whenNull(x: Int?) = when (x) { null -> "a"; else -> "b" }
            """.trimIndent(),
            catalog,
        )

        val mutants = MutantCatalog.read(catalog)
        // 5·6행 `when (x)`는 값이 하나뿐이거나 `Int?` 대상이라 switch가 되지 않아 `x == 1`·`x == null`도 변이함.
        val comparisons = mutants.filterNot { it.operator.endsWith("Return") }
        assertEquals(mapOf(1 to 1, 2 to 1, 3 to 1, 4 to 2, 5 to 1, 6 to 1), comparisons.groupingBy { it.line }.eachCount())
        // 1~3행은 Boolean, 4행은 Int를 돌려줌. 5·6행은 String이라 반환값 변이체가 없음.
        assertEquals(
            listOf(1 to "TrueReturn", 1 to "FalseReturn", 2 to "TrueReturn", 2 to "FalseReturn",
                3 to "TrueReturn", 3 to "FalseReturn", 4 to "ZeroReturn"),
            (mutants - comparisons.toSet()).map { it.line to it.operator },
        )

        // 사용자가 쓴 `== 1`만 뒤집힘. 널 검사는 그대로라 `null`을 넣어도 NPE가 나지 않음.
        activeMutant = comparisons.single { it.line == 3 }.id
        assertEquals(false, loader.call("safeThenEquals", "a"))
        assertEquals(true, loader.call("safeThenEquals", null))
    }
}
