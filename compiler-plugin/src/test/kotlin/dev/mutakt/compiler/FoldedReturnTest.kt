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
        assertEquals(listOf("FalseReturn", "NegateComparison"), operators("less"))
        assertEquals(listOf("NegateComparison", "TrueReturn"), operators("greater"))
        // `* -1.0`↔`/ -1.0`은 늘 같은 값이라 ReplaceArithmetic이 없음. 접힌 `-0.0`은 0.0과 달라 ZeroReturn은 남음.
        assertEquals(listOf("ZeroReturn"), operators("negativeZero"))
        assertEquals(listOf("ReplaceArithmetic"), operators("positiveZero"))
        // 같은 안정 Int를 두 번 읽은 `x - x`는 늘 0이라 0을 돌려주는 변이체만 뺌.
        assertEquals(listOf("ReplaceArithmetic"), operators("cancelled"))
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

    private val identity = """
        class Counter { var n = 0; val next: Int get() = n++ }
        fun int(x: Int) = x - x
        fun long(x: Long) = x - x
        fun alias(x: Int): Int { val a = x; val b = a; return a - b }
        fun local(x: Int): Int { val a = x + 1; return a - a }
        fun byte(x: Byte): Int = x - x
        fun short(x: Short): Int = x - x
        fun widened(x: Byte): Int = x - x.toInt()
        fun widenedLong(x: Int): Long = x.toLong() - x.toLong()
        fun narrowed(x: Int): Int = x - x.toShort()
        fun narrowedLong(x: Long): Long = x - x.toInt()
        fun different(x: Int, y: Int) = x - y
        fun mutable(x: Int): Int { var v = x; return v - v }
        fun reassigned(x: Int): Int { var v = x; return v - v.also { v = 7 } }
        fun double(x: Double): Double = x - x
        fun float(x: Float): Float = x - x
        fun getter(c: Counter): Int = c.next - c.next
        fun property(c: Counter) = c.n - c.n
    """.trimIndent()

    /**
     * `x - x` on one stable integer is zero for every input, so only its ZeroReturn is left out. The arithmetic mutant
     * `x + x` is not equivalent and stays. A narrowing conversion, a different value, a `var`, a call or a floating-point
     * number (NaN, infinities) keeps its ZeroReturn, because a test can tell the result from zero.
     */
    @Test
    fun `a stable integer minus itself loses only the equivalent zero return`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(identity, catalog)
        val mutants = MutantCatalog.read(catalog)
        val lines = identity.lines()
        fun operators(name: String) = mutants.filter { lines[it.line - 1].startsWith("fun $name(") }.map { it.operator }.sorted()
        fun site(name: String, operator: String) = mutants.single { lines[it.line - 1].startsWith("fun $name(") && it.operator == operator }.id

        val equivalent = listOf("ReplaceArithmetic")
        val kept = listOf("ReplaceArithmetic", "ZeroReturn")
        for (name in listOf("int", "long", "alias", "byte", "short", "widened", "widenedLong")) assertEquals(equivalent, operators(name), name)
        assertEquals(listOf("ReplaceArithmetic", "ReplaceArithmetic"), operators("local"))
        for (name in listOf("narrowed", "narrowedLong", "different", "mutable", "reassigned", "double", "float", "getter", "property")) {
            assertEquals(kept, operators(name), name)
        }

        // The mutant that stays is live: x + x differs from zero.
        activeMutant = site("int", "ReplaceArithmetic")
        assertEquals(10, loader.call("int", 5))
        activeMutant = NO_MUTANT
        assertEquals(0, loader.call("int", Int.MIN_VALUE))
        assertEquals(0L, loader.call("long", Long.MAX_VALUE))
        assertEquals(0, loader.call("widened", Byte.MIN_VALUE))
        // The zero returns that stay really differ from the original result.
        activeMutant = site("narrowed", "ZeroReturn")
        assertEquals(0, loader.call("narrowed", 65536))
        activeMutant = NO_MUTANT
        assertEquals(65536, loader.call("narrowed", 65536))
        activeMutant = site("narrowedLong", "ZeroReturn")
        assertEquals(0L, loader.call("narrowedLong", 1L shl 32))
        activeMutant = NO_MUTANT
        assertEquals(1L shl 32, loader.call("narrowedLong", 1L shl 32))
        activeMutant = site("double", "ZeroReturn")
        assertEquals(0.0, loader.call("double", Double.NaN))
        activeMutant = NO_MUTANT
        assertEquals(true, (loader.call("double", Double.NaN) as Double).isNaN())
        assertEquals(true, (loader.call("double", Double.POSITIVE_INFINITY) as Double).isNaN())
        assertEquals(0.0, loader.call("double", -0.0))
        activeMutant = site("float", "ZeroReturn")
        assertEquals(0f, loader.call("float", Float.NaN))
        activeMutant = NO_MUTANT
        assertEquals(true, (loader.call("float", Float.NaN) as Float).isNaN())
        val counter = loader.loadClass("Counter").getConstructor().newInstance()
        activeMutant = site("getter", "ZeroReturn")
        assertEquals(0, loader.call("getter", counter))
        activeMutant = NO_MUTANT
        assertEquals(-1, loader.call("getter", counter))
    }
}
