package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.InvocationTargetException

class OperandCompletionTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    @Test
    fun `an assignment whose value cannot finish does not introduce another possible write`(@TempDir dir: File) {
        val source = """
            fun refund(active: Boolean, cancel: Boolean): Int {
                var amount = 0
                if (active) amount = 1
                if (cancel) amount = error("cancelled")
                if (amount == 1 && !active) return 5
                return amount
            }
            fun manual(active: Boolean, cancel: Boolean, allowed: Boolean): Int {
                var amount = 0
                if (active) amount = 1
                if (cancel) amount = if (allowed) 1 else error("cancelled")
                if (amount == 1 && !active) return 5
                return 0
            }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val returns = MutantCatalog.read(catalog).filter { it.operator == "ZeroReturn" }.sortedBy { it.line }
        assertEquals(listOf(6, 12), returns.map { it.line })
        fun values() = listOf(loader.call("refund", true, false), loader.call("manual", false, true, true))
        assertEquals(listOf(1, 5), values())
        activeMutant = returns.first().id
        assertEquals(listOf(0, 5), values())
        activeMutant = returns.last().id
        assertEquals(listOf(1, 0), values())
        val failure = assertThrows(InvocationTargetException::class.java) { loader.call("refund", false, true) }
        assertEquals("cancelled", failure.cause?.message)
    }

    @Test
    fun `a failing throw operand still sends its own exception to the handler`(@TempDir dir: File) {
        val source = """
            fun fallback(active: Boolean, text: String): Int {
                try {
                    if (!active) return 0
                    throw error(text)
                } catch (e: Exception) {
                    if (!active) return 1
                    return 2
                }
            }
            fun parse(active: Boolean, text: String): Int {
                try {
                    if (!active) return text.toInt()
                    throw error(text)
                } catch (e: Exception) {
                    if (!active) return 1
                    return 0
                }
            }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val returns = MutantCatalog.read(catalog).filter { it.operator == "ZeroReturn" }.sortedBy { it.line }
        assertEquals(listOf(7, 12, 15), returns.map { it.line })
        fun values() = listOf(
            loader.call("fallback", true, "missing"), loader.call("parse", false, "42"), loader.call("parse", false, "invalid"),
        )
        val original = listOf(2, 42, 1)
        assertEquals(original, values())
        for ((i, mutant) in returns.withIndex()) {
            activeMutant = mutant.id
            assertEquals(original.toMutableList().apply { set(i, 0) }, values())
        }
    }
}
