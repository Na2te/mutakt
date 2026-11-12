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

    @Test
    fun `all five operators compile and execute for signed primitive types`() {
        val types = listOf("Byte", "Short", "Int", "Long", "Float", "Double")
        val operators = listOf("+", "-", "*", "/", "%")
        val catalog = File(temp, "mutants.tsv")
        val source = types.flatMap { type -> operators.mapIndexed { index, op ->
            "fun ${type.lowercase()}$index(a: $type, b: $type) = a $op b"
        } }.joinToString("\n")
        val loader = compile(source, catalog)
        assertEquals(30, catalog.readLines().drop(1).size)
        types.forEachIndexed { typeIndex, type ->
            val a: Number = when (type) { "Byte" -> 12.toByte(); "Short" -> 12.toShort(); "Long" -> 12L; "Float" -> 12f; "Double" -> 12.0; else -> 12 }
            val b: Number = when (type) { "Byte" -> 3.toByte(); "Short" -> 3.toShort(); "Long" -> 3L; "Float" -> 3f; "Double" -> 3.0; else -> 3 }
            operators.indices.forEach { index ->
                activeMutant = NO_MUTANT
                val name = "${type.lowercase()}$index"
                val original = loader.call(name, a, b) as Number
                assertEquals(listOf(15.0, 9.0, 36.0, 4.0, 0.0)[index], original.toDouble())
                activeMutant = "#${typeIndex * 5 + index}"
                val mutated = loader.call(name, a, b) as Number
                assertEquals(original.javaClass, mutated.javaClass)
                assertEquals(listOf(9.0, 15.0, 4.0, 36.0, 36.0)[index], mutated.toDouble())
            }
        }
    }

    @Test
    fun `mixed signatures preserve result types and nested operands run once in order`() {
        val loader = compile("""
            val log = StringBuilder()
            fun left(): Int { log.append("L"); return 12 }
            fun right(): Int { log.append("R"); return 3 }
            fun calculate(): String { log.clear(); val result = left() + right(); return log.toString() + result }
            fun mixed(a: Int, b: Double): Double = a * b
            fun nested(a: Long, b: Long): Long = (a + b) * b
        """)
        assertEquals("LR15", loader.call("calculate"))
        activeMutant = "#0"
        assertEquals("LR9", loader.call("calculate"))
        activeMutant = "#1"
        assertEquals(4.0, loader.call("mixed", 12, 3.0))
        activeMutant = "#2"
        assertEquals(27L, loader.call("nested", 12L, 3L))
        activeMutant = "#3"
        assertEquals(5L, loader.call("nested", 12L, 3L))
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
        assertEquals(1, catalog.readLines().size)
    }
}
