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
