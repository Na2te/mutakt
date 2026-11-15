package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ArithmeticMutationTest {
    @TempDir lateinit var temp: File

    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    /** [catalog]에서 [operator]의 변이체 번호. 수를 반환하는 함수는 반환값 변이체(ZeroReturn)도 함께 생겨 번호가 섞임. */
    private fun ids(catalog: File, operator: String) = MutantCatalog.read(catalog).filter { it.operator == operator }.map { it.id }

    @Test
    fun `all five operators compile and execute for signed primitive types`() {
        val types = listOf("Byte", "Short", "Int", "Long", "Float", "Double")
        val operators = listOf("+", "-", "*", "/", "%")
        val catalog = File(temp, "mutants.tsv")
        val source = types.flatMap { type -> operators.mapIndexed { index, op ->
            "fun ${type.lowercase()}$index(a: $type, b: $type) = a $op b"
        } }.joinToString("\n")
        val loader = compile(source, catalog)
        // 함수마다 연산 하나와 그 결과를 돌려주는 반환 하나.
        assertEquals(List(30) { listOf("ReplaceArithmetic", "ZeroReturn") }.flatten(), MutantCatalog.read(catalog).map { it.operator })
        val arithmetic = ids(catalog, "ReplaceArithmetic")
        val zero = ids(catalog, "ZeroReturn")
        types.forEachIndexed { typeIndex, type ->
            val a: Number = when (type) { "Byte" -> 12.toByte(); "Short" -> 12.toShort(); "Long" -> 12L; "Float" -> 12f; "Double" -> 12.0; else -> 12 }
            val b: Number = when (type) { "Byte" -> 3.toByte(); "Short" -> 3.toShort(); "Long" -> 3L; "Float" -> 3f; "Double" -> 3.0; else -> 3 }
            operators.indices.forEach { index ->
                activeMutant = NO_MUTANT
                val name = "${type.lowercase()}$index"
                val original = loader.call(name, a, b) as Number
                assertEquals(listOf(15.0, 9.0, 36.0, 4.0, 0.0)[index], original.toDouble())
                activeMutant = arithmetic[typeIndex * 5 + index]
                val mutated = loader.call(name, a, b) as Number
                assertEquals(original.javaClass, mutated.javaClass)
                assertEquals(listOf(9.0, 15.0, 4.0, 36.0, 36.0)[index], mutated.toDouble())
                activeMutant = zero[typeIndex * 5 + index]
                val zeroed = loader.call(name, a, b) as Number
                assertEquals(original.javaClass, zeroed.javaClass)
                assertEquals(0.0, zeroed.toDouble())
            }
        }
    }

    @Test
    fun `mixed signatures preserve result types and nested operands run once in order`() {
        val catalog = File(temp, "mixed.tsv")
        val loader = compile("""
            val log = StringBuilder()
            fun left(): Int { log.append("L"); return 12 }
            fun right(): Int { log.append("R"); return 3 }
            fun calculate(): String { log.clear(); val result = left() + right(); return log.toString() + result }
            fun mixed(a: Int, b: Double): Double = a * b
            fun nested(a: Long, b: Long): Long = (a + b) * b
        """, catalog)
        val arithmetic = ids(catalog, "ReplaceArithmetic")
        assertEquals(4, arithmetic.size)
        assertEquals("LR15", loader.call("calculate"))
        activeMutant = arithmetic[0]
        assertEquals("LR9", loader.call("calculate"))
        activeMutant = arithmetic[1]
        assertEquals(4.0, loader.call("mixed", 12, 3.0))
        activeMutant = arithmetic[2]
        assertEquals(27L, loader.call("nested", 12L, 3L))
        activeMutant = arithmetic[3]
        assertEquals(5L, loader.call("nested", 12L, 3L))
    }

    @Test
    fun `compound assignments preserve original and mutated arithmetic`() {
        val catalog = File(temp, "assignments.tsv")
        val loader = compile("""
            fun plus(a: Int, b: Int): Int { var total = a; total += b; return total }
            fun minus(a: Int, b: Int): Int { var total = a; total -= b; return total }
            fun times(a: Int, b: Int): Int { var total = a; total *= b; return total }
            fun div(a: Int, b: Int): Int { var total = a; total /= b; return total }
            fun rem(a: Int, b: Int): Int { var total = a; total %= b; return total }
        """, catalog)
        assertEquals(List(5) { listOf("ReplaceArithmetic", "ZeroReturn") }.flatten(), MutantCatalog.read(catalog).map { it.operator })
        val arithmetic = ids(catalog, "ReplaceArithmetic")
        listOf("plus", "minus", "times", "div", "rem").forEachIndexed { index, name ->
            activeMutant = NO_MUTANT
            assertEquals(listOf(15, 9, 36, 4, 0)[index], loader.call(name, 12, 3))
            activeMutant = arithmetic[index]
            assertEquals(listOf(9, 15, 4, 36, 36)[index], loader.call(name, 12, 3))
        }
    }

    @Test
    fun `user operators unsigned char strings and unary operations are excluded`() {
        val catalog = File(temp, "excluded.tsv")
        compile("""
            class NumberLike { operator fun plus(other: NumberLike) = this }
            fun custom(a: NumberLike, b: NumberLike) = a + b
            fun unsigned(a: UInt, b: UInt) = a + b
            fun char(a: Char, b: Int) = a + b
            fun string(a: String, b: Int) = a + b
            fun unary(a: Int) = -a
        """, catalog)
        // 산술 변이체는 없음. `unary`가 돌려주는 Int만 반환값 변이체를 받음.
        assertEquals(listOf("ZeroReturn" to 7), MutantCatalog.read(catalog).map { it.operator to it.line })
    }
}
