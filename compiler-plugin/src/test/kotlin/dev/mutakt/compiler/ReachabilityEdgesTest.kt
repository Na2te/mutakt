package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ReachabilityEdgesTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    @Test
    fun `default arguments and initializers preserve reachable paths through try and when`(@TempDir dir: File) {
        val source = """
            class Computed(x: Int) {
                val value = try {
                    try {
                        if (x < 0) throw IllegalArgumentException()
                        x + 4
                    } finally {
                        if (x == -1) throw IllegalArgumentException()
                    }
                } catch (ex: IllegalArgumentException) {
                    if (x >= 0) x + 90
                    else x + 5
                }
            }
            fun construct(x: Int) = Computed(x).value
            fun defaulted(x: Int, value: Int = when (val key = x) {
                7 -> if (x != 7) x + 91
                     else x + 6
                else -> x + 7
            }) = value
            fun defaults(x: Int) = defaulted(x)
            fun read(x: Int): Int {
                lateinit var name: String
                try {
                    if (x < 0) throw IllegalArgumentException()
                    if (x == 0) name = "ready"
                    // Reading the local itself must remain a possible throw site.
                    val snapshot = name
                    return 1
                } catch (ex: RuntimeException) {
                    if (x >= 0) return x + 8
                    return x + 9
                }
            }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val arithmetic = MutantCatalog.read(catalog).filter { it.operator == "ReplaceArithmetic" }
        val operands = arithmetic.associateBy { source.lines()[it.line - 1].substringAfterLast("x + ").toInt() }
        assertEquals((4..9).toSet(), operands.keys)
        assertEquals(6, arithmetic.size)
        for ((index, name) in listOf("construct", "defaults", "read").withIndex()) {
            for ((offset, x) in listOf(7, -2).withIndex()) {
                val addend = 4 + index * 2 + offset
                activeMutant = NO_MUTANT
                assertEquals(x + addend, loader.call(name, x), name)
                activeMutant = operands.getValue(addend).id
                assertEquals(x - addend, loader.call(name, x), name)
            }
        }
    }

    @Test
    fun `ordering keeps NaN and overloaded operations distinct from primitive arithmetic`(@TempDir dir: File) {
        val source = """
            fun ordered(a: Double, b: Double, m: Int): Int {
                if (b == b) return m + 1
                if (a <= b) return m + 2
                if (a > b) return m + 3
                return m + 4
            }
            fun linked(a: Int, b: Int, c: Int, d: Int, m: Int): Int {
                if (a < 9 || d > 3) return m + 5
                if (a <= b && c <= d && b <= c) return m + 6
                return m + 7
            }
            class Amount(val n: Int) {
                operator fun minus(other: Amount): Int = other.n
                operator fun compareTo(other: Amount): Int = other.n
            }
            fun custom(x: Amount) = x - x
            @Suppress("mutakt") operator fun Boolean.minus(other: Boolean) = if (this == other) 3 else 5
            fun extension(x: Boolean) = x - x
            fun compare(x: Amount, m: Int): Int {
                if (x.compareTo(x) > 0) return m + 8
                return m + 9
            }
            fun mixed(x: Byte, y: Int, m: Int): Int {
                if (x.compareTo(y) < 0) return m + 10
                return m + 11
            }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val sites = MutantCatalog.read(catalog)
        val sums = sites.filter { it.operator == "ReplaceArithmetic" }.associateBy {
            source.lines()[it.line - 1].substringAfter("m + ").toInt()
        }
        assertEquals(setOf(1, 4, 5, 7, 8, 9, 10, 11), sums.keys)
        fun check(name: String, addend: Int, vararg args: Any) {
            activeMutant = NO_MUTANT
            assertEquals(30 + addend, loader.call(name, *args, 30))
            activeMutant = sums.getValue(addend).id
            assertEquals(30 - addend, loader.call(name, *args, 30))
        }
        check("ordered", 1, Double.NaN, -0.0)
        check("ordered", 4, 1.0, Double.NaN)
        check("linked", 5, 8, 0, 0, 0)
        check("linked", 7, 9, 11, 0, 3)
        val amount = loader.loadClass("Amount").getConstructor(Int::class.javaPrimitiveType)
        check("compare", 8, amount.newInstance(5))
        check("compare", 9, amount.newInstance(-5))
        check("mixed", 10, 1.toByte(), 256)
        check("mixed", 11, 1.toByte(), -256)
        val custom = source.lines().indexOfFirst { "fun custom" in it } + 1
        activeMutant = NO_MUTANT
        assertEquals(7, loader.call("custom", amount.newInstance(7)))
        activeMutant = sites.single { it.line == custom && it.operator == "ZeroReturn" }.id
        assertEquals(0, loader.call("custom", amount.newInstance(7)))
        // Unlike Amount, a Boolean has a known primitive range. The operation is still user-defined.
        val extension = source.lines().indexOfFirst { "fun extension" in it } + 1
        activeMutant = NO_MUTANT
        assertEquals(3, loader.call("extension", true))
        activeMutant = sites.single { it.line == extension && it.operator == "ZeroReturn" }.id
        assertEquals(0, loader.call("extension", true))
    }
}
