package dev.mutakt.compiler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** 정수형에서 바꿔도 늘 같은 값을 내는 산술 변이체는 만들지 않는지 봄. */
class EquivalentArithmeticTest {
    @Test
    fun `integer arithmetic with an identity constant on the right gets no ReplaceArithmetic`(@TempDir dir: File) {
        // 'S'는 ReplaceArithmetic 없음, 'M'은 있음. 대조군은 상수가 왼쪽이거나 값이 다르거나 부동소수인 경우임.
        val lines = listOf(
            "fun plusZero(x: Int) = x + 0" to 'S',
            "fun minusZero(x: Long) = x - 0L" to 'S',
            "fun timesOne(x: Int) = x * 1" to 'S',
            "fun divOne(x: Short) = x / 1" to 'S',
            "fun timesMinusOne(x: Int) = x * -1" to 'S',
            "fun divMinusOne(x: Long) = x / -1L" to 'S',
            "fun compound(x: Int): Int {" to ' ',
            "    var y = x" to ' ',
            "    y += 0" to 'S',
            "    y /= 1" to 'S',
            "    return y" to ' ',
            "}" to ' ',
            "fun plusOne(x: Int) = x + 1" to 'M',
            "fun zeroPlus(x: Int) = 0 + x" to 'M',
            "fun remOne(x: Int) = x % 1" to 'M',
            "fun timesTwo(x: Int) = x * 2" to 'M',
            "fun doublePlusZero(x: Double) = x + 0.0" to 'M',
            "fun doubleTimesOne(x: Double) = x * 1.0" to 'M',
        )
        val catalog = File(dir, "mutants.tsv")
        compile(lines.joinToString("\n") { it.first }, catalog)

        val arithmetic = MutantCatalog.read(catalog).filter { it.operator == "ReplaceArithmetic" }.map { it.line }.toSet()
        fun marked(mark: Char) = lines.indices.filter { lines[it].second == mark }.map { it + 1 }.toSet()
        assertEquals(emptySet<Int>(), arithmetic intersect marked('S'), "lines with ReplaceArithmetic: $arithmetic")
        assertEquals(marked('M'), arithmetic intersect marked('M'), "lines with ReplaceArithmetic: $arithmetic")
    }

    @Test
    fun `the left-out replacements give the original value at the integer limits`() {
        // 넘침도 JVM에서 두 연산이 같은 값을 냄. `Int.MIN_VALUE / -1`은 예외 없이 `Int.MIN_VALUE`임.
        for (x in listOf(Int.MIN_VALUE, -1, 0, 1, Int.MAX_VALUE)) {
            assertEquals(x * -1, x / -1)
            assertEquals(x * 1, x / 1)
            assertEquals(x + 0, x - 0)
        }
        for (x in listOf(Long.MIN_VALUE, -1L, 0L, 1L, Long.MAX_VALUE)) {
            assertEquals(x * -1, x / -1)
            assertEquals(x + 0, x - 0)
        }
        for (x in listOf(Short.MIN_VALUE, Short.MAX_VALUE)) assertEquals(x * -1, x / -1)
        for (x in listOf(Byte.MIN_VALUE, Byte.MAX_VALUE)) assertEquals(x * -1, x / -1)
    }
}
