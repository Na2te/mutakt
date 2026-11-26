package dev.mutakt.compiler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** 바꿔도 늘 같은 값을 내는 산술 변이체는 만들지 않고, 소수 상수의 변이체는 남기는지 봄. */
class EquivalentArithmeticTest {
    @Test
    fun `arithmetic with an identity constant on the right gets no ReplaceArithmetic`(@TempDir dir: File) {
        // 'S'는 ReplaceArithmetic 없음, 'M'은 있음. 대조군은 상수가 왼쪽이거나 값이 다르거나 왼쪽이 부동소수인 `± 0`인 경우임.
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
            "fun doubleTimesOne(x: Double) = x * 1.0" to 'S',
            "fun doubleDivMinusOne(x: Double) = x / -1.0" to 'S',
            "fun floatTimesMinusOne(x: Float) = x * -1f" to 'S',
            "fun doubleTimesIntOne(x: Double) = x * 1" to 'S',
            "fun intTimesDoubleOne(x: Int) = x * 1.0" to 'S',
            "fun doubleMinusZero(x: Double) = x - 0.0" to 'M',
            "fun intPlusDoubleZero(x: Int) = x + 0.0" to 'S',
            "fun bytePlusDoubleZero(x: Byte) = x + 0.0" to 'S',
            "fun longMinusFloatZero(x: Long) = x - 0f" to 'S',
            "fun intPlusNegativeZero(x: Int) = x + -0.0" to 'S',
            "fun doublePlusIntZero(x: Double) = x + 0" to 'M',
            "fun floatMinusZero(x: Float) = x - 0f" to 'M',
            "fun tax(price: Int) = price * 1.1" to 'M',
            "fun half(n: Int) = n + 0.5" to 'M',
            "fun neg(n: Long) = n * -1.5f" to 'M',
            "fun almostOne(x: Double) = x / 1.0000000000000002" to 'M',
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

    @Test
    fun `the left-out floating replacements give the same bits for special values`() {
        // 비트까지 같아서 `-0.0`·무한대·NaN·비정규수도 구별되지 않음. `± 0.0`은 `-0.0`에서 달라 남김.
        val doubles = listOf(0.0, -0.0, 3.5, -1e-310, Double.MIN_VALUE, Double.MAX_VALUE, Double.NEGATIVE_INFINITY, Double.NaN)
        for (x in doubles) {
            assertEquals((x * 1.0).toRawBits(), (x / 1.0).toRawBits(), "$x")
            assertEquals((x * -1.0).toRawBits(), (x / -1.0).toRawBits(), "$x")
        }
        val floats = listOf(0f, -0f, 3.5f, Float.MIN_VALUE, Float.MAX_VALUE, Float.POSITIVE_INFINITY, Float.NaN)
        for (x in floats) {
            assertEquals((x * 1f).toRawBits(), (x / 1f).toRawBits(), "$x")
            assertEquals((x * -1f).toRawBits(), (x / -1f).toRawBits(), "$x")
        }
        assertNotEquals((-0.0 + 0.0).toRawBits(), (-0.0 - 0.0).toRawBits())
    }

    @Test
    fun `an integer plus or minus a floating zero gives the same bits`() {
        // 정수를 바꾼 부동소수는 `-0.0`이 아니라서 `+ ±0.0`과 `- ±0.0`이 같은 비트를 냄. 반올림도 바꾸기 전에 끝남.
        for (b in Byte.MIN_VALUE..Byte.MAX_VALUE) {
            val x = b.toByte()
            assertEquals((x + 0.0).toRawBits(), (x - 0.0).toRawBits(), "$x")
            assertEquals((x + -0.0).toRawBits(), (x - -0.0).toRawBits(), "$x")
        }
        for (x in listOf(Int.MIN_VALUE, -1, 0, 1, 16_777_217, Int.MAX_VALUE)) {
            assertEquals((x + 0.0).toRawBits(), (x - 0.0).toRawBits(), "$x")
            assertEquals((x + 0f).toRawBits(), (x - 0f).toRawBits(), "$x")
        }
        for (x in listOf(Long.MIN_VALUE, -1L, 0L, 1L, (1L shl 53) + 1, Long.MAX_VALUE)) {
            assertEquals((x + 0.0).toRawBits(), (x - 0.0).toRawBits(), "$x")
            assertEquals((x + 0f).toRawBits(), (x - 0f).toRawBits(), "$x")
        }
    }

    @Test
    fun `an integer plus a floating zero gets no ReplaceArithmetic and a floating one matches the hand edit`(@TempDir dir: File) {
        // 왼쪽이 부동소수라야 `-0.0`에서 `+ 0.0`과 `- 0.0`이 갈림. `Byte + 0.0`을 남기던 때는 어떤 테스트로도 잡을 수 없었음.
        val source = """
            fun mixed(x: Byte): String = "" + (x + 0.0).toRawBits()
            fun mixedFloat(x: Int): String = "" + (x - 0f).toRawBits()
            fun floating(d: Double): String = "" + (d + 0.0).toRawBits()
        """.trimIndent()
        val edits = mapOf(
            ("floating" to "ReplaceArithmetic") to "fun floating_ReplaceArithmetic(d: Double): String = \"\" + (d - 0.0).toRawBits()",
        )
        assertMatchesHandEdits(
            dir, source, edits,
            mapOf(
                "mixed" to (Byte.MIN_VALUE..Byte.MAX_VALUE).map { it.toByte() },
                "mixedFloat" to listOf(Int.MIN_VALUE, -1, 0, 1, 16_777_217, Int.MAX_VALUE),
                "floating" to listOf(0.0, -0.0, 3.5, Double.NaN, Double.NEGATIVE_INFINITY),
            ),
        )
    }

    @Test
    fun `a right operand K2 folds to one is left out and a user unaryMinus is not a constant`(@TempDir dir: File) {
        // `3 - 2`는 안쪽 변이로 바뀐 뒤에는 상수로 보이지 않아 `x / (3 - 2)`↔`x * (3 - 2)`를 남겼음. 모든 `Byte`에서 같은 값임.
        // 이름만 보고 `unaryMinus(1)`을 `-1`로 셌던 때는 2를 돌려주는 사용자 함수의 `x * unaryMinus(1)`이 빠졌음(8에서 16과 4).
        val source = """
            fun folded(x: Byte): String = "" + x / (3 - 2)
            @Suppress("mutakt") fun unaryMinus(n: Int): Int = 3 - n
            fun scale(x: Int): String = "" + x * unaryMinus(1)
            fun negated(x: Long): String = "" + x / -1L
        """.trimIndent()
        // `folded`에는 안쪽 `3 - 2`↔`3 + 2`만 남음. `-1L`은 `1L.unaryMinus()`이지만 K2가 계산하는 내장 연산이라 상수임.
        val edits = mapOf(
            ("folded" to "ReplaceArithmetic") to "fun folded_ReplaceArithmetic(x: Byte): String = \"\" + x / (3 + 2)",
            ("scale" to "ReplaceArithmetic") to "fun scale_ReplaceArithmetic(x: Int): String = \"\" + x / unaryMinus(1)",
        )
        assertMatchesHandEdits(
            dir, source, edits,
            mapOf(
                "folded" to (Byte.MIN_VALUE..Byte.MAX_VALUE).map { it.toByte() },
                "scale" to listOf(8, 0, -3),
                "negated" to listOf(Long.MIN_VALUE, -1L, 5L),
            ),
        )
    }

    @Test
    fun `fractional constants keep ReplaceArithmetic and it matches the hand edit`(@TempDir dir: File) {
        // 소수 상수를 정수로 잘라 0·±1로 보던 때는 `price * 1.1`·`n + 0.5`·`n * -1.5f`의 변이체가 빠졌음.
        // 반환 변이체가 섞이지 않게 String으로 돌려줌. `ratio`·`flip`은 같은 값이라 변이체가 없고 `shift`는 `-0.0`에서 다름.
        val source = """
            fun tax(price: Int): String = "" + price * 1.1
            fun half(n: Int): String = "" + (n + 0.5)
            fun neg(n: Long): String = "" + n * -1.5f
            fun ratio(n: Int): String = "" + n * 1.0
            fun flip(d: Double): String = "" + (d / -1.0).toRawBits()
            fun shift(d: Double): String = "" + (d - 0.0).toRawBits()
        """.trimIndent()
        val edits = mapOf(
            ("tax" to "ReplaceArithmetic") to "fun tax_ReplaceArithmetic(price: Int): String = \"\" + price / 1.1",
            ("half" to "ReplaceArithmetic") to "fun half_ReplaceArithmetic(n: Int): String = \"\" + (n - 0.5)",
            ("neg" to "ReplaceArithmetic") to "fun neg_ReplaceArithmetic(n: Long): String = \"\" + n / -1.5f",
            ("shift" to "ReplaceArithmetic") to "fun shift_ReplaceArithmetic(d: Double): String = \"\" + (d + 0.0).toRawBits()",
        )
        val ints = listOf(0, 3, 10, -7)
        val doubles = listOf(0.0, -0.0, 3.5, Double.NaN, Double.MAX_VALUE, Double.MIN_VALUE, Double.NEGATIVE_INFINITY)
        assertMatchesHandEdits(
            dir, source, edits,
            mapOf("tax" to ints, "half" to ints, "neg" to listOf(0L, 3L, -4L), "ratio" to ints, "flip" to doubles, "shift" to doubles),
        )
    }
}
