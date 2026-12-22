package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ArithmeticCatchTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    @Test
    fun `overflow cannot enter a catch but division and overloaded or throwing operands can`(@TempDir dir: File) {
        val wrapping = mapOf(
            "add" to "x + 1",
            "subtract" to "2L - x",
            "multiply" to "x * 3",
            "byteAdd" to "b + s",
            "shortMultiply" to "s * x",
        )
        val throwing = mapOf(
            "divide" to "1 / x",
            "remainder" to "1 % x",
            "member" to "amount + x",
            "extension" to "other + x",
            "argument" to "x + fail()",
            "receiver" to "fail() + x",
        )
        val source = buildString {
            appendLine("@Suppress(\"mutakt\") fun fail(): Int = throw ArithmeticException()")
            appendLine("class Amount { @Suppress(\"mutakt\") operator fun plus(x: Int): Int = fail() }")
            appendLine("class Other")
            appendLine("@Suppress(\"mutakt\") operator fun Other.plus(x: Int): Int = fail()")
            for ((name, op) in wrapping + throwing) {
                appendLine("fun $name(x: Int, m: Int): Int {")
                appendLine("    val b: Byte = 7")
                appendLine("    val s: Short = 2")
                // Loading an object inside try would itself be a potential throw site.
                appendLine("    val amount = Amount()")
                appendLine("    val other = Other()")
                appendLine("    try {")
                appendLine("        if (x < 0) throw ArithmeticException()")
                appendLine("        val result = $op")
                appendLine("        return 42")
                appendLine("    } catch (e: ArithmeticException) {")
                appendLine("        if (x >= 0) return m + 10")
                appendLine("        return m + 11")
                appendLine("    }")
                appendLine("}")
            }
        }
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val lines = source.lines()
        val sites = MutantCatalog.read(catalog).filter { it.operator == "ReplaceArithmetic" }
        fun site(name: String, amount: Int): Mutant? {
            val line = lines.indexOfFirst { "fun $name(" in it }
            val target = lines.indices.first { it > line && "return m + $amount" in lines[it] } + 1
            return sites.singleOrNull { it.line == target }
        }
        fun checkLive(name: String, x: Int, amount: Int) {
            activeMutant = NO_MUTANT
            assertEquals(30 + amount, loader.call(name, x, 30), name)
            activeMutant = checkNotNull(site(name, amount)) { name }.id
            assertEquals(30 - amount, loader.call(name, x, 30), name)
        }
        for (name in wrapping.keys) {
            activeMutant = NO_MUTANT
            assertEquals(42, loader.call(name, Int.MAX_VALUE, 30), name)
            assertEquals(null, site(name, 10), name)
        }
        for (name in throwing.keys) checkLive(name, 0, 10)
        for (name in wrapping.keys + throwing.keys) checkLive(name, -1, 11)
    }
}
