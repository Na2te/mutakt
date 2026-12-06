package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * A local that starts at a literal holds it until some assignment runs, so a test the literal fails is reachable only after
 * an assignment, and then the facts true at every assignment hold. Those facts count only if they name values bound before
 * the local, and only if every assignment was seen.
 *
 * A line ending in `// dead` or `// live` holds one `x == 7` test. It has a mutant exactly when it is live, and every live
 * line is run once to show that it really runs.
 */
class FlagReachabilityTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    private val source = """
        fun guarded(x: Int, y: Int): Int {
            var seen = 0
            if (x < y) seen++
            if (seen > 0 && x >= y) {
                return if (x == 7) 1 else 2 // dead
            }
            return 3
        }
        fun guardedLong(x: Long, y: Long): Int {
            var seen = 0L
            if (x < y) seen += 2
            if (seen != 0L && x >= y) {
                return if (x == 7L) 1 else 2 // dead
            }
            return 3
        }
        fun inlineRepeat(x: Int, y: Int): Int {
            var seen = 0
            repeat(2) { if (x < y) seen++ }
            if (seen > 0 && x >= y) {
                return if (x == 7) 1 else 2 // dead
            }
            return 3
        }
        fun neverWritten(x: Int, y: Int): Int {
            var seen = 0
            if (seen > 0) {
                return if (x == 7) 1 else 2 // dead
            }
            return 3
        }
        fun unguarded(x: Int, y: Int): Int {
            var seen = 0
            if (x < y) seen++
            seen += 1
            if (seen > 0 && x >= y) {
                return if (x == 7) 1 else 2 // live
            }
            return 3
        }
        fun otherGuard(x: Int, y: Int): Int {
            var seen = 0
            if (x < y) seen++ else if (x == y) seen++
            if (seen > 0 && x >= y) {
                return if (x == 7) 1 else 2 // live
            }
            return 3
        }
        fun startsSatisfied(x: Int, y: Int): Int {
            var seen = 5
            if (x < y) seen++
            if (seen > 0 && x >= y) {
                return if (x == 7) 1 else 2 // live
            }
            return 3
        }
        fun loopBinding(x: Int, y: Int): Int {
            var seen = 0
            for (k in 0..2) {
                if (seen > 0 && k >= y) {
                    return if (x == 7) 1 else 2 // live
                }
                if (k < y) seen++
            }
            return 3
        }
        fun lambdaParameter(x: Int, y: Int): Int {
            var seen = 0
            val bump = { i: Int -> if (i < y) seen++ }
            bump(0)
            bump(5)
            if (seen > 0 && x >= y) {
                return if (x == 7) 1 else 2 // live
            }
            return 3
        }
        fun delayedWrite(x: Int, y: Int): Int {
            var seen = 0
            val bump = { seen++ }
            if (x < y) bump()
            bump()
            if (seen > 0 && x >= y) {
                return if (x == 7) 1 else 2 // live
            }
            return 3
        }
        fun mutableGuard(x: Int, y: Int): Int {
            var seen = 0
            var low = x
            if (low < y) seen++
            low = y + 1
            if (seen > 0 && low >= y) {
                return if (x == 7) 1 else 2 // live
            }
            return 3
        }
    """.trimIndent()

    private val lines = source.lines()

    @Test
    fun `a flag test keeps its body unless every assignment shares a fact that contradicts it`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog, arguments = listOf("-Xverify-ir=error"))
        val sites = MutantCatalog.read(catalog)
        var dead = 0
        var live = 0
        lines.forEachIndexed { index, line ->
            val isLive = line.endsWith("// live")
            if (isLive || line.endsWith("// dead")) {
                if (isLive) live++ else dead++
                val found = sites.any { it.line == index + 1 && it.operator == "NegateEquality" }
                assertEquals(isLive, found, line)
            }
        }
        assertEquals(4, dead)
        assertEquals(7, live)

        // Every live body runs for some input, and the dead ones never do.
        fun call(name: String, x: Int, y: Int): Any? = loader.call(name, x, y)
        assertEquals(3, call("guarded", 2, 1))
        assertEquals(3, call("guarded", 1, 2))
        assertEquals(2, call("unguarded", 2, 1))
        assertEquals(2, call("otherGuard", 1, 1))
        assertEquals(2, call("startsSatisfied", 2, 1))
        assertEquals(2, call("loopBinding", 0, 1))
        assertEquals(2, call("lambdaParameter", 2, 1))
        assertEquals(2, call("delayedWrite", 2, 1))
        assertEquals(2, call("mutableGuard", 0, 1))
        assertEquals(3, loader.call("guardedLong", 2L, 1L))
        assertEquals(3, call("inlineRepeat", 2, 1))
        assertEquals(3, call("neverWritten", 2, 1))
    }

    @Test
    fun `eight combinations retain the facts from a flag assignment`(@TempDir dir: File) {
        val sample = """
            fun flags(a: Boolean, b: Boolean, c: Boolean, d: Boolean, e: Boolean, f: Boolean, x: Int): Int {
                var seen = 0
                if (e || f) seen = 1
                if ((a || b || c || d) && seen > 0) {
                    if (!e && !f) return if (x == 7) 1 else 2
                    return if (x == 8) 3 else 4
                }
                return 5
            }
        """.trimIndent()
        checkFlagCases(dir, sample, 6) { flags -> flags.take(4).any { it } && flags.takeLast(2).any { it } }
    }

    @Test
    fun `eight alternative paths to one assignment exclude the all false case`(@TempDir dir: File) {
        val sample = """
            fun flags(a: Boolean, b: Boolean, c: Boolean, d: Boolean, e: Boolean, f: Boolean, g: Boolean, h: Boolean, x: Int): Int {
                var seen = 0
                if (a || b || c || d || e || f || g || h) seen = 1
                if (seen > 0) {
                    if (!a && !b && !c && !d && !e && !f && !g && !h) return if (x == 7) 1 else 2
                    return if (x == 8) 3 else 4
                }
                return 5
            }
        """.trimIndent()
        checkFlagCases(dir, sample, 8) { flags -> flags.any { it } }
    }

    @Test
    fun `more specific writes preserve the condition shared by every write to a flag`(@TempDir dir: File) {
        val parameters = ('a'..'k').joinToString { "$it: Boolean" }
        val sample = buildString {
            appendLine("fun flags($parameters, marker: Int): Int {")
            appendLine("    var seen = 0")
            appendLine("    if (a || b) seen = 1")
            for (extra in 'c'..'k') appendLine("    if ((a || b) && $extra) seen = 2")
            appendLine("    if (seen > 0) {")
            appendLine("        if (!a && !b) return marker + 11")
            appendLine("        return marker + 12")
            appendLine("    }")
            appendLine("    return marker + 13")
            appendLine("}")
        }
        val plain = compile(sample, enabled = false)
        val hand = compile(sample.replace("marker + 11", "marker - 11"), enabled = false)
        val catalog = File(dir, "flags.tsv")
        val measured = compile(sample, catalog)
        for (mask in 0 until (1 shl 11)) {
            val flags = Array(11) { bit -> mask and (1 shl bit) != 0 }
            val expected = if (flags[0] || flags[1]) 12 else 13
            assertEquals(expected, plain.call("flags", *flags, 0))
            assertEquals(expected, hand.call("flags", *flags, 0))
            assertEquals(expected, measured.call("flags", *flags, 0))
        }
        val additions = MutantCatalog.read(catalog).filter { it.operator == "ReplaceArithmetic" }
        val lines = sample.lines()
        assertEquals(listOf("return marker + 12", "return marker + 13"), additions.map { lines[it.line - 1].trim() })
    }

    @Test
    fun `matching an assignment at two writes preserves the reachable Boolean combinations`(@TempDir dir: File) {
        val sample = """
            fun overlap(a: Boolean, b: Boolean, marker: Int): Int {
                var first = 0
                var second = 0
                if (a || b) first = 1
                if (a || b) second = 1
                if (first > 0 && second > 0) {
                    if (a && !b) return marker + 11
                    if (!a && b) return marker + 12
                    if (a && b) return marker + 13
                    return marker + 14
                }
                return marker + 15
            }
            fun reversed(a: Boolean, b: Boolean, marker: Int): Int {
                var first = 0
                var second = 0
                if (a || b) first = 1
                if (!a || b) second = 1
                if (first > 0 && second > 0) {
                    if (a && !b) return marker + 21
                    if (!a && !b) return marker + 22
                    if (a) return marker + 23
                    return marker + 24
                }
                return marker + 25
            }
        """.trimIndent()
        val plain = compile(sample, enabled = false)
        val hand = compile(sample.replace("marker +", "marker -"), enabled = false)
        val catalog = File(dir, "flags.tsv")
        val measured = compile(sample, catalog)
        val sourceLines = sample.lines()
        val additions = MutantCatalog.read(catalog).filter { it.operator == "ReplaceArithmetic" }
            .associateBy { sourceLines[it.line - 1].substringAfter("marker + ").toInt() }
        val reached = mutableSetOf<Int>()
        for (function in listOf("overlap", "reversed")) {
            for (a in listOf(false, true)) for (b in listOf(false, true)) {
                activeMutant = NO_MUTANT
                val result = plain.call(function, a, b, 0) as Int
                reached += result
                assertEquals(result, measured.call(function, a, b, 0))
                assertEquals(-result, hand.call(function, a, b, 0))
                assertTrue(result in additions, "$function($a, $b) reaches marker + $result")
                activeMutant = additions.getValue(result).id
                assertEquals(-result, measured.call(function, a, b, 0))
            }
        }
        assertEquals(reached, additions.keys)
    }

    private fun checkFlagCases(dir: File, sample: String, flagCount: Int, reachesBody: (List<Boolean>) -> Boolean) {
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(sample, catalog)
        val sites = MutantCatalog.read(catalog).filter { it.operator == "NegateEquality" || it.operator == "ZeroReturn" }
        assertEquals(listOf(6 to "NegateEquality", 6 to "ZeroReturn", 8 to "ZeroReturn"), sites.map { it.line to it.operator })

        for (mask in 0 until (1 shl flagCount)) {
            val flags = List(flagCount) { mask and (1 shl it) != 0 }
            for (x in listOf(7, 8)) {
                val expected = when {
                    !reachesBody(flags) -> 5
                    x == 8 -> 3
                    else -> 4
                }
                assertEquals(expected, loader.call("flags", *flags.toTypedArray(), x))
            }
        }
    }
}
