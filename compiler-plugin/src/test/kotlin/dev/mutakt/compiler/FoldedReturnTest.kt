package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * 백엔드가 상수 하나로 접는 식(`1 - 1`, `1 < 2`)을 반환할 때, 접힌 값과 같은 상수를 돌려주는 반환 변이체만 빼고 식 안의
 * 피연산자 변이체와 다른 상수 변이체는 남기는지 봄. 접히지 않는 식과 `-0.0`은 그대로 변이함.
 */
class FoldedReturnTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    private val source = """
        var calls = 0
        @Suppress("mutakt") fun tick(): Int { calls++; return 1 }
        fun zero() = 1 - 1
        fun less() = 1 < 2
        fun greater() = 1 > 2
        fun negativeZero(): Double = 0.0 * -1.0
        fun positiveZero(): Double = 0.0 - 0.0
        fun cancelled(x: Int) = x - x
        fun wide(): Long = 2L - 2L
        fun two(): Int { return 3 - 1 }
        fun same(): Boolean = 1 == 1
        fun effect(): Int = tick() - tick()
    """.trimIndent()

    private val lines = source.lines()
    private fun lineOf(name: String) = lines.indexOfFirst { it.startsWith("fun $name(") } + 1
    private fun bits(value: Any?) = java.lang.Double.doubleToRawLongBits(value as Double)

    @Test
    fun `only the return constant equal to the folded value is left out`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val mutants = MutantCatalog.read(catalog)
        fun operators(name: String) = mutants.filter { it.line == lineOf(name) }.map { it.operator }.sorted()

        assertEquals(listOf("ReplaceArithmetic"), operators("zero"))
        assertEquals(listOf("ConditionalBoundary", "FalseReturn", "NegateComparison"), operators("less"))
        assertEquals(listOf("ConditionalBoundary", "NegateComparison", "TrueReturn"), operators("greater"))
        assertEquals(listOf("ReplaceArithmetic", "ZeroReturn"), operators("negativeZero"))
        assertEquals(listOf("ReplaceArithmetic"), operators("positiveZero"))
        assertEquals(listOf("ReplaceArithmetic", "ZeroReturn"), operators("cancelled"))
        assertEquals(listOf("ReplaceArithmetic"), operators("wide"))
        assertEquals(listOf("ReplaceArithmetic", "ZeroReturn"), operators("two"))
        assertEquals(listOf("FalseReturn", "NegateEquality"), operators("same"))
        // 호출 둘이 끼어 접히지 않으므로 0을 돌려주는 변이체도 남음.
        assertEquals(listOf("ReplaceArithmetic", "ZeroReturn"), operators("effect"))

        // 남은 상수 변이체는 실제로 값을 바꾸고, 켜지 않으면 원래 값과 부작용이 그대로임.
        fun site(name: String, operator: String) = mutants.single { it.line == lineOf(name) && it.operator == operator }.id
        assertEquals(bits(-0.0), bits(loader.call("negativeZero")))
        activeMutant = site("negativeZero", "ZeroReturn")
        assertEquals(bits(0.0), bits(loader.call("negativeZero")))
        activeMutant = site("less", "FalseReturn")
        assertEquals(false, loader.call("less"))
        activeMutant = site("two", "ZeroReturn")
        assertEquals(0, loader.call("two"))
        activeMutant = NO_MUTANT
        assertEquals(0, loader.call("effect"))
        assertEquals(2, loader.loadClass("SourceKt").getMethod("getCalls").invoke(null))
    }
}
