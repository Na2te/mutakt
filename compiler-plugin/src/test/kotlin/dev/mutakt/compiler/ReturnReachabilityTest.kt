package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ReturnReachabilityTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    @Test
    fun `the Boolean operand of a reified type check does not determine its return value`(@TempDir dir: File) {
        val source = """
            inline fun <reified T> acceptsFlag() = false is T
            inline fun <reified T> rejectsFlag() = true !is T
            fun flags() = listOf(acceptsFlag<Boolean>(), acceptsFlag<Int>(), rejectsFlag<Boolean>(), rejectsFlag<Int>())
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val returns = MutantCatalog.read(catalog).filter { it.operator in setOf("TrueReturn", "FalseReturn") }
        val expected = mapOf(
            (1 to "TrueReturn") to listOf(true, true, false, true),
            (1 to "FalseReturn") to listOf(false, false, false, true),
            (2 to "TrueReturn") to listOf(true, false, true, true),
            (2 to "FalseReturn") to listOf(true, false, false, false),
        )
        assertEquals(expected.keys, returns.map { it.line to it.operator }.toSet())
        assertEquals(listOf(true, false, false, true), loader.call("flags"))
        for (mutant in returns) {
            activeMutant = mutant.id
            assertEquals(expected.getValue(mutant.line to mutant.operator), loader.call("flags"))
        }
    }

    @Test
    fun `many item codes still require one of the two permissions`(@TempDir dir: File) {
        val source = """
            fun price(member: Boolean, guest: Boolean, codes: List<Int>): Int {
                val a = codes[0]
                val b = codes[1]
                val c = codes[2]
                val d = codes[3]
                val e = codes[4]
                val f = codes[5]
                val g = codes[6]
                val h = codes[7]
                val i = codes[8]
                if ((a == 1 && member) || (b == 1 && guest) || (c == 1 && member) ||
                    (d == 1 && guest) || (e == 1 && member) || (f == 1 && guest) ||
                    (g == 1 && member) || (h == 1 && guest) || (i == 1 && member)) {
                    if (!member && !guest) return 7
                    return 8
                }
                return 9
            }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val returns = MutantCatalog.read(catalog).filter { it.operator == "ZeroReturn" }.sortedBy { it.line }
        assertEquals(listOf("return 8", "return 9"), returns.map { source.lines()[it.line - 1].trim() })
        fun prices() = listOf(
            loader.call("price", false, false, List(9) { 1 }),
            loader.call("price", true, false, List(9) { if (it == 8) 1 else 0 }),
            loader.call("price", false, true, List(9) { if (it == 7) 1 else 0 }),
        )
        assertEquals(listOf(9, 8, 8), prices())
        activeMutant = returns.first().id
        assertEquals(listOf(9, 0, 0), prices())
        activeMutant = returns.last().id
        assertEquals(listOf(0, 8, 8), prices())
    }

    @Test
    fun `a price assigned under a flag keeps that condition across a finally block`(@TempDir dir: File) {
        val source = """
            var visits = 0
            @Suppress("mutakt") fun visit() { visits++ }
            @Suppress("mutakt") fun ready() = visits % 2 == 0
            fun price(available: Boolean, paid: Boolean, free: Boolean): Int {
                var amount = 0
                if (paid) amount = 1
                if (!available) return 0
                if (ready()) try { visit() } finally { visit() }
                if (amount == 1) visit() else if (!free) return 1
                if (!paid && !free) return 2
                return 3
            }
            fun discount(allowed: Boolean): Int {
                val max = 3
                var total = 0
                if (allowed) total = 3
                if (max == total && !allowed) return 5
                return total
            }
            fun balance(s: String): Int {
                val empty = s.isEmpty()
                var n = 0
                if (empty) n = 1
                if (n == 1 && !empty) return 5
                return n
            }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val returns = MutantCatalog.read(catalog).filter { it.operator == "ZeroReturn" }.sortedBy { it.line }
        val exits = returns.map { source.lines()[it.line - 1].trim().substringAfterLast("return ") }
        assertEquals(listOf("1", "3", "total", "n"), exits)
        fun values() = listOf(
            loader.call("price", true, false, false), loader.call("price", true, true, false),
            loader.call("discount", true), loader.call("balance", ""),
        )
        val original = listOf(1, 3, 3, 1)
        assertEquals(original, values())
        for ((i, mutant) in returns.withIndex()) {
            activeMutant = mutant.id
            assertEquals(original.toMutableList().apply { set(i, 0) }, values())
        }
    }

    @Test
    fun `a join retains the initial bound and a catch retains the guard on the object call`(@TempDir dir: File) {
        val source = """
            @Suppress("mutakt") fun record() {}
            object Tracker { fun fail() { error("tracked") } }
            fun price(x: Int, y: Int): Int {
                if (x <= 0) return 0
                if (y > 0) record()
                if (x < 0) return 1
                return 2
            }
            fun tracked(active: Boolean): Int {
                try { if (!active) return 0; Tracker.fail() }
                catch (e: Exception) {
                    if (!active) return 1
                    return 3
                }
                return 0
            }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val returns = MutantCatalog.read(catalog).filter { it.operator == "ZeroReturn" }.sortedBy { it.line }
        assertEquals(listOf("return 2", "return 3"), returns.map { source.lines()[it.line - 1].trim() })
        fun values() = listOf(loader.call("price", 1, -1), loader.call("price", 2, 1), loader.call("tracked", true))
        assertEquals(listOf(2, 2, 3), values())
        activeMutant = returns.first().id
        assertEquals(listOf(0, 0, 3), values())
        activeMutant = returns.last().id
        assertEquals(listOf(2, 2, 0), values())
    }

    @Test
    fun `return candidates respect integer bounds and unordered floating point comparisons`(@TempDir dir: File) {
        val source = """
            fun high(x: Long, y: Long): Int {
                if (y == Long.MAX_VALUE && x < y) return 1
                return 0
            }
            fun ordered(x: Int, y: Int, z: Int): Int {
                if (y < z && x == Int.MAX_VALUE && x <= y) return 2
                return 0
            }
            fun unbounded(v: Double, lo: Double, hi: Double): Int {
                if (v < lo) return 0
                if (v < hi && lo != lo) return 3
                return 0
            }
            fun never(v: Double): Int {
                if (v < Double.NaN) return 4
                return 0
            }
            fun twice(x: Int) = x + x
            fun difference(x: Int) = x - x
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val returns = MutantCatalog.read(catalog).filter { it.operator == "ZeroReturn" }.sortedBy { it.line }
        val expected = source.lines().mapIndexedNotNull { i, line ->
            (i + 1).takeIf { "return 1" in line || "return 3" in line || "fun twice" in line }
        }
        assertEquals(expected, returns.map { it.line })
        fun values() = listOf(
            loader.call("high", Long.MAX_VALUE - 1, Long.MAX_VALUE),
            loader.call("unbounded", 1.0, Double.NaN, 2.0),
            loader.call("twice", 7),
        )
        val original = listOf(1, 3, 14)
        assertEquals(original, values())
        for ((i, mutant) in returns.withIndex()) {
            activeMutant = mutant.id
            assertEquals(original.toMutableList().apply { set(i, 0) }, values())
        }
    }
}
