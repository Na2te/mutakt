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
        assertEquals(listOf(6, 10, 11, 13), mutants.map { it.line })
        assertEquals(List(4) { "ReplaceArithmetic" }, mutants.map { it.operator })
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
        assertEquals(mapOf(1 to 1, 2 to 1, 3 to 1, 4 to 2, 5 to 1, 6 to 1), mutants.groupingBy { it.line }.eachCount())

        // 사용자가 쓴 `== 1`만 뒤집힘. 널 검사는 그대로라 `null`을 넣어도 NPE가 나지 않음.
        activeMutant = mutants.single { it.line == 3 }.id
        assertEquals(false, loader.call("safeThenEquals", "a"))
        assertEquals(true, loader.call("safeThenEquals", null))
    }
}
