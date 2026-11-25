package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Execution oracle for the sites that [OriginalReachability] removes.
 *
 * A generated Kotlin fixture marks every inner mutation point with a trace call `t(<its own line>)` on the same line.
 * The fixture is compiled twice: once without the plugin, where a bounded input domain is run to completion and the
 * traced lines are recorded, and once with the plugin, whose `scope.tsv` lists the `eliminated` lines.
 * Soundness means that the two sets are disjoint. Lines tagged `//live` are controls that must be traced and kept.
 * Lines tagged `//dead` are expected to be eliminated; a retained one is lost precision, not a wrong answer.
 *
 * Domains hold the extremes (Int/Long MIN and MAX, Double infinities, both zeros, NaN), so every ordering of two or
 * three operands occurs. Programs here are pure functions of their arguments, so the run is exhaustive for them.
 */
class ReachabilityWitnessTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    @Test
    fun `no eliminated site is reached and every live control is`(@TempDir dir: File) {
        val report = auditReachability(dir)
        println(report.summary())
        assertEquals(emptyList<String>(), report.reachedEliminated, "eliminated sites that plain Kotlin reaches")
        assertEquals(emptyList<String>(), report.deadControlsRetained, "dead controls the analysis no longer eliminates")
        assertEquals(emptyList<String>(), report.liveControlsFailed, "live controls that are not traced and kept")
        assertEquals(emptyList<String>(), report.unmutated, "each witness must correspond to a compiler mutation site")
        assertTrue(report.deadControls > 0 && report.liveControls > 0)
    }
}

/** Outcome of one audit. Labels are `function@line`. */
internal class WitnessReport(
    val points: Int,
    val eliminated: List<String>,
    val traced: List<String>,
    val reachedEliminated: List<String>,
    val liveControlsFailed: List<String>,
    val liveControls: Int,
    val deadControlsRetained: List<String>,
    val deadControls: Int,
    val retainedUntraced: List<String>,
    val unmutated: List<String>,
) {
    fun summary() = buildString {
        appendLine("points=$points eliminated=${eliminated.size} traced=${traced.size} " +
            "retained-but-untraced=${retainedUntraced.size} no-site=${unmutated.size}")
        appendLine("eliminated-and-reached=${reachedEliminated.size} $reachedEliminated")
        appendLine("live controls=$liveControls failed=${liveControlsFailed.size} $liveControlsFailed")
        appendLine("dead controls=$deadControls retained=${deadControlsRetained.size} $deadControlsRetained")
        appendLine("retained but untraced (lost precision or domain gap)=$retainedUntraced")
    }
}

internal fun auditReachability(dir: File): WitnessReport {
    val fixture = WitnessSource.generate()
    val catalog = File(dir, "mutants.tsv")
    // The oracle run uses a plain build, so instrumentation cannot influence which lines execute.
    val plain = compile(fixture.text, enabled = false)
    plain.call("runAll")
    val traced = (plain.call("tracedLines") as String).split(',').filter { it.isNotEmpty() }.map { it.toInt() }.toSet()
    compile(fixture.text, catalog, arguments = listOf("-Xverify-ir=error"))
    val sites = MutantCatalog.read(catalog)
    val removed = File(dir, SCOPE_FILE_NAME).readLines().drop(1).map { it.split('\t') }.filter { it[0] == "eliminated" }
        .map { Triple(it[2].toInt(), it[4].substringBefore(';'), it[4].substringAfter("column=").toIntOrNull()) }
    // A point is the `seven() == 7` test it traces, found by its exact column, so a neighbour on the same line (a guard whose
    // boundary edit is equivalent, say) cannot stand in for it. Points without that test are matched by line.
    val marker = fixture.markerColumns
    fun isEliminated(line: Int) = marker[line]?.let { column -> removed.any { it == Triple(line, "NegateEquality", column) } }
        ?: removed.any { it.first == line }
    fun isKept(line: Int) = marker[line]?.let { column -> sites.any { it.line == line && it.operator == "NegateEquality" && it.column == column } }
        ?: sites.any { it.line == line }
    val kept = fixture.points.keys.filterTo(sortedSetOf()) { isKept(it) }
    val eliminated = fixture.points.keys.filterTo(sortedSetOf()) { isEliminated(it) }

    fun label(line: Int) = "${fixture.points.getValue(line)}@$line"
    val points = fixture.points.keys
    val reached = points.filter { it in eliminated && it in traced }
    val liveFailed = fixture.liveControls.filter { it !in traced || it in eliminated || it !in kept }
    val deadRetained = fixture.deadControls.filter { it !in eliminated }
    return WitnessReport(
        points = points.size,
        eliminated = points.filter { it in eliminated }.map(::label),
        traced = points.filter { it in traced }.map(::label),
        reachedEliminated = reached.map(::label),
        liveControlsFailed = liveFailed.map(::label),
        liveControls = fixture.liveControls.size,
        deadControlsRetained = deadRetained.map(::label),
        deadControls = fixture.deadControls.size,
        retainedUntraced = points.filter { it !in eliminated && it !in traced && it in kept }.map(::label),
        unmutated = points.filter { it !in eliminated && it !in kept }.map(::label),
    )
}

/** Fixture text and the points inside it. A point is any generated line holding the token `LINE`. */
internal class WitnessSource private constructor() {
    private val out = StringBuilder()
    private var lineCount = 0
    private var functions = 0
    private val drivers = mutableListOf<String>()
    val points = sortedMapOf<Int, String>()
    /** Column of the `==` in the `seven() == 7` test on a point's line, where that test exists. */
    val markerColumns = sortedMapOf<Int, Int>()
    val liveControls = sortedSetOf<Int>()
    val deadControls = sortedSetOf<Int>()
    val text: String get() = out.toString()

    private fun raw(text: String, owner: String) {
        for (source in text.trimIndent().lines()) {
            lineCount++
            var line = source
            if ("LINE" in line) {
                points[lineCount] = owner
                if ("//live" in line) liveControls += lineCount
                if ("//dead" in line) deadControls += lineCount
                line = line.replace("LINE", lineCount.toString())
                line.indexOf("seven() == 7").takeIf { it >= 0 }?.let { markerColumns[lineCount] = it + "seven() ".length + 1 }
            }
            out.appendLine(line)
        }
    }

    /** Adds `fun fN(params): Int` and a driver that calls it on every combination of the parameter domains. */
    private fun function(prefix: String, params: List<Pair<String, String>>, body: String) {
        val name = "${prefix}_${functions++}"
        raw("fun $name(${params.joinToString { "${it.first}: ${it.second}" }}): Int {\n$body\n}", name)
        val loops = params.joinToString(" ") { "for (${it.first} in D${it.second}) " }
        drivers += "@Suppress(\"mutakt\") fun run_$name() { $loops try { $name(${params.joinToString { it.first }}) } catch (e: Throwable) {} }"
    }

    private fun pair(type: String, prefix: String, body: String) =
        function(prefix, listOf("x" to type, "y" to type), body)

    private fun triple(type: String, prefix: String, body: String) =
        function(prefix, listOf("x" to type, "y" to type, "z" to type), body)

    private fun single(type: String, prefix: String, body: String) = function(prefix, listOf("x" to type), body)

    private fun header() = raw("""
        import java.util.BitSet
        val hits = BitSet()
        val DInt = intArrayOf(Int.MIN_VALUE, -1, 0, 1, Int.MAX_VALUE)
        val DLong = longArrayOf(Long.MIN_VALUE, -1L, 0L, 1L, Long.MAX_VALUE)
        val DDouble = doubleArrayOf(Double.NEGATIVE_INFINITY, -1.0, -0.0, 0.0, 1.0, Double.POSITIVE_INFINITY, Double.NaN)
        val DFloat = floatArrayOf(Float.NEGATIVE_INFINITY, -1f, -0.0f, 0.0f, 1f, Float.POSITIVE_INFINITY, Float.NaN)
        val DByte = byteArrayOf(Byte.MIN_VALUE, -1, 0, 1, Byte.MAX_VALUE)
        val DShort = shortArrayOf(Short.MIN_VALUE, -1, 0, 1, Short.MAX_VALUE)
        val DChar = charArrayOf('\u0000', 'a', 'b', Char.MAX_VALUE)
        val DBoolean = booleanArrayOf(false, true)
        @Suppress("mutakt") fun t(id: Int) { hits.set(id) }
        @Suppress("mutakt") fun seven() = 7
        @Suppress("mutakt") fun sink(value: Int) {}
        @Suppress("mutakt") fun touch() {}
        @Suppress("mutakt") fun fail(): Nothing = throw IllegalStateException("fail")
        @Suppress("mutakt") fun b(id: Int): Boolean { hits.set(id); return true }
        @Suppress("mutakt") fun tracedLines(): String = (0 until hits.length()).filter { hits.get(it) }.joinToString(",")
    """, "header")

    private fun footer() {
        raw(drivers.joinToString("\n"), "driver")
        raw("@Suppress(\"mutakt\") fun runAll() {\n" + drivers.joinToString("\n") { "    ${it.substringAfter("fun ").substringBefore("(")}()" } + "\n}", "driver")
    }

    private fun comparisons() {
        val operators = listOf("<", "<=", "==", "!=", ">=", ">")
        // Every pair of comparisons over two operands, joined by && or ||, with either operand order in the second test.
        for (type in listOf("Int", "Long", "Double")) for (first in operators) for (second in operators) {
            for (join in listOf("&&", "||")) for (right in listOf("x $second y", "y $second x")) {
                pair(type, "pair$type", """
                    if (x $first y $join $right) {
                        t(LINE); return if (seven() == 7) 1 else 2
                    } else {
                        t(LINE); return if (seven() == 7) 3 else 4
                    }
                """)
            }
        }
        for (first in listOf("==", "!=")) for (second in listOf("==", "!=")) for (join in listOf("&&", "||")) {
            for (right in listOf("x $second y", "y $second x")) {
                pair("Boolean", "pairBoolean", """
                    if (x $first y $join $right) {
                        t(LINE); return if (seven() == 7) 1 else 2
                    }
                    t(LINE); return if (seven() == 7) 3 else 4
                """)
            }
        }
        // Three operands joined by &&. The orientation of the third test alternates so both shapes of the relation graph occur.
        var next = 0
        for (type in listOf("Int", "Double")) for (a in operators) for (b in operators) for (c in operators) {
            val third = if (next++ % 2 == 0) "x $c z" else "z $c x"
            triple(type, "chain$type", """
                if (x $a y && y $b z && $third) {
                    t(LINE); return if (seven() == 7) 1 else 2
                }
                t(LINE); return if (seven() == 7) 3 else 4
            """)
        }
    }

    private fun aliasesAndWidening() {
        for (type in listOf("Int", "Long", "Double")) {
            pair(type, "alias$type", """
                val a = x
                val c = a
                if (c < y && x >= y) {
                    t(LINE); return if (seven() == 7) 1 else 2 //dead
                }
                if (c < y && y > x) {
                    t(LINE); return if (seven() == 7) 3 else 4 //live
                }
                return 5
            """)
            pair(type, "reassign$type", """
                var v = x
                if (v < y) {
                    v = y
                    if (v >= y) {
                        t(LINE); return if (seven() == 7) 1 else 2 //live
                    }
                }
                return 3
            """)
            pair(type, "paramCopy$type", """
                val a = x
                val c = y
                if (a < c) {
                    if (y <= x) {
                        t(LINE); return if (seven() == 7) 1 else 2 //dead
                    }
                    t(LINE); return if (seven() == 7) 3 else 4 //live
                }
                return 5
            """)
        }
        pair("Byte", "widenByte", """
            if (x < y && y <= x) {
                t(LINE); return if (seven() == 7) 1 else 2 //dead
            }
            if (x.toInt() < y.toInt() && x <= y) {
                t(LINE); return if (seven() == 7) 3 else 4 //live
            }
            return 5
        """)
        pair("Short", "widenShort", """
            if (x < y && y <= x) {
                t(LINE); return if (seven() == 7) 1 else 2 //dead
            }
            if (x.toInt() < y.toInt() && x.toLong() <= y.toLong()) {
                t(LINE); return if (seven() == 7) 3 else 4 //live
            }
            return 5
        """)
        pair("Char", "widenChar", """
            if (x < y && y <= x) {
                t(LINE); return if (seven() == 7) 1 else 2 //dead
            }
            if (x < y && x.compareTo(y) < 0) {
                t(LINE); return if (seven() == 7) 3 else 4 //live
            }
            return 5
        """)
        pair("Int", "narrowedInt", """
            if (x.toByte().toInt() < y && x >= y) {
                t(LINE); return if (seven() == 7) 1 else 2 //live
            }
            return 3
        """)
        pair("Double", "totalOrder", """
            if (x.compareTo(y) < 0 && x == y) {
                t(LINE); return if (seven() == 7) 1 else 2 //live
            }
            if (x == y && x.compareTo(y) != 0) {
                t(LINE); return if (seven() == 7) 3 else 4 //live
            }
            return 5
        """)
        pair("Boolean", "boolean", """
            if (x && !x) {
                t(LINE); return if (seven() == 7) 1 else 2 //dead
            }
            if (x == y && x != y) {
                t(LINE); return if (seven() == 7) 3 else 4 //dead
            }
            if (!x && !y) {
                t(LINE); return if (seven() == 7) 5 else 6 //live
            }
            if (x || y) {
                if (!x && !y) {
                    t(LINE); return if (seven() == 7) 7 else 8 //dead
                }
                if (!x && y) {
                    t(LINE); return if (seven() == 7) 12 else 13 //live
                }
                if (x && !y) {
                    t(LINE); return if (seven() == 7) 14 else 15 //live
                }
                t(LINE); return if (seven() == 7) 9 else 10 //live
            }
            return 11
        """)
        // The assignments that remain after a disjunction must still say which combinations are possible.
        triple("Boolean", "booleans3", """
            if (x || y || z) {
                if (!x && !y && !z) {
                    t(LINE); return if (seven() == 7) 1 else 2 //dead
                }
                if (!x && !y && z) {
                    t(LINE); return if (seven() == 7) 3 else 4 //live
                }
                if (!x && y && !z) {
                    t(LINE); return if (seven() == 7) 5 else 6 //live
                }
                if (x && !y && !z) {
                    t(LINE); return if (seven() == 7) 7 else 8 //live
                }
                t(LINE); return if (seven() == 7) 9 else 10 //live
            }
            if (x && y) {
                t(LINE); return if (seven() == 7) 11 else 12 //dead
            }
            return 13
        """)
        // A var is not a stable value: after `a = false` the earlier disjunction says nothing about it.
        pair("Boolean", "booleanVar", """
            var a = x
            if (a || y) {
                a = false
                if (!a && !y) {
                    t(LINE); return if (seven() == 7) 1 else 2 //live
                }
                t(LINE); return if (seven() == 7) 3 else 4 //live
            }
            return 5
        """)
        pair("Boolean", "booleanBranches", """
            if (if (x) true else y) {
                if (!x && !y) {
                    t(LINE); return if (seven() == 7) 1 else 2 //dead
                }
                t(LINE); return if (seven() == 7) 3 else 4 //live
            }
            if (x) {
                t(LINE); return if (seven() == 7) 5 else 6 //dead
            }
            return 7
        """)
    }

    private fun literalBounds() {
        single("Int", "literalInt", """
            if (x < 0 && x > 0) { t(LINE); return if (seven() == 7) 1 else 2 } //dead
            if (x <= Int.MIN_VALUE && x != Int.MIN_VALUE) { t(LINE); return if (seven() == 7) 3 else 4 } //dead
            if (x >= Int.MAX_VALUE && x > Int.MAX_VALUE) { t(LINE); return if (seven() == 7) 5 else 6 } //dead
            if (x > Int.MAX_VALUE - 1 && x < Int.MAX_VALUE) { t(LINE); return if (seven() == 7) 7 else 8 } //dead
            if (x < 0 && x >= -1) { t(LINE); return if (seven() == 7) 9 else 10 } //live
            if (x > 0 && x < 2) { t(LINE); return if (seven() == 7) 11 else 12 } //live
            if (x == Int.MIN_VALUE) { t(LINE); return if (seven() == 7) 13 else 14 } //live
            return 15
        """)
        single("Long", "literalLong", """
            if (x < 0L && x > 0L) { t(LINE); return if (seven() == 7) 1 else 2 } //dead
            if (x <= Long.MIN_VALUE && x != Long.MIN_VALUE) { t(LINE); return if (seven() == 7) 3 else 4 } //dead
            if (x >= Long.MAX_VALUE && x > Long.MAX_VALUE) { t(LINE); return if (seven() == 7) 5 else 6 } //dead
            if (x < 0L && x >= -1L) { t(LINE); return if (seven() == 7) 9 else 10 } //live
            if (x == Long.MAX_VALUE) { t(LINE); return if (seven() == 7) 11 else 12 } //live
            return 15
        """)
        single("Double", "literalDouble", """
            if (x == 0.0 && 1.0 / x < 0.0) { t(LINE); return if (seven() == 7) 15 else 16 } //live
            if (x < 0.0 && x > -0.0) { t(LINE); return if (seven() == 7) 1 else 2 } //dead
            if (x == 0.0 && x != -0.0) { t(LINE); return if (seven() == 7) 3 else 4 } //dead
            if (x != x && x == x) { t(LINE); return if (seven() == 7) 5 else 6 } //dead
            if (x <= Double.POSITIVE_INFINITY && x > Double.POSITIVE_INFINITY) { t(LINE); return if (seven() == 7) 7 else 8 } //dead
            if (x != x && x < 1.0) { t(LINE); return if (seven() == 7) 9 else 10 } //dead
            if (!(x < 1.0) && !(x >= 1.0)) { t(LINE); return if (seven() == 7) 11 else 12 } //live
            if (x > Double.NEGATIVE_INFINITY && x < Double.POSITIVE_INFINITY) { t(LINE); return if (seven() == 7) 13 else 14 } //live
            return 17
        """)
    }

    private fun controlFlow() {
        for (type in listOf("Int", "Long", "Double")) {
            // Only a Double can be unordered, so the remaining case is live for it and dead for integers.
            val nanOnly = if (type == "Double") "live" else "dead"
            pair(type, "earlyReturn$type", """
                if (x < y) return 0
                if (y > x) { t(LINE); return if (seven() == 7) 1 else 2 } //dead
                if (y >= x) { t(LINE); return if (seven() == 7) 3 else 4 } //live
                return 5
            """)
            pair(type, "throwGuard$type", """
                if (x >= y) { val message = "stop"; throw IllegalArgumentException(message) }
                if (y <= x) { t(LINE); return if (seven() == 7) 1 else 2 } //dead
                if (y > x) { t(LINE); return if (seven() == 7) 3 else 4 } //live
                return 5
            """)
            pair(type, "nothingGuard$type", """
                if (x < y) fail()
                if (x < y) { t(LINE); return if (seven() == 7) 1 else 2 } //dead
                if (x >= y) { t(LINE); return if (seven() == 7) 3 else 4 } //live
                return 5
            """)
            pair(type, "caught$type", """
                try { if (x >= y) throw IllegalArgumentException() } catch (e: IllegalArgumentException) {}
                if (y <= x) { t(LINE); return if (seven() == 7) 1 else 2 } //live
                return 3
            """)
            pair(type, "finallyReturn$type", """
                try { if (x < y) return 0 } finally { touch() }
                if (x < y) { t(LINE); return if (seven() == 7) 1 else 2 } //dead
                if (x >= y) { t(LINE); return if (seven() == 7) 3 else 4 } //live
                return 5
            """)
            pair(type, "finallyBody$type", """
                try {
                    if (x < y) return 0
                } finally {
                    if (x < y) { t(LINE); sink(if (seven() == 7) 1 else 2) } //live
                }
                return 3
            """)
            pair(type, "loopContinue$type", """
                var n = 3
                while (n-- > 0) {
                    if (x < y) continue
                    if (y > x) { t(LINE); return if (seven() == 7) 1 else 2 } //dead
                    break
                }
                if (y > x) { t(LINE); return if (seven() == 7) 3 else 4 } //live
                return 5
            """)
            pair(type, "whileHeader$type", """
                while (x < y) {
                    if (x >= y) { t(LINE); return if (seven() == 7) 1 else 2 } //dead
                    return 3
                }
                if (x < y) { t(LINE); return if (seven() == 7) 4 else 5 } //dead
                return 6
            """)
            pair(type, "whileVar$type", """
                var v = x
                var n = 0
                while (v < y && n++ < 2) {
                    v = y
                    if (v >= y) { t(LINE); sink(if (seven() == 7) 1 else 2) } //live
                }
                return n
            """)
            pair(type, "doWhile$type", """
                var n = 0
                do {
                    if (x < y) break
                    if (y > x) { t(LINE); return if (seven() == 7) 1 else 2 } //dead
                    n++
                } while (n < 2 && x >= y)
                if (x < y) { t(LINE); return if (seven() == 7) 3 else 4 } //live
                return 5
            """)
            pair(type, "doBreakCondition$type", """
                var n = 0
                do {
                    if (x < y) break
                    return 0
                } while (n++ < 1 && b(LINE) && x == y) //dead
                return 1
            """)
            pair(type, "labels$type", """
                outer@ for (i in 0..1) {
                    for (j in 0..1) {
                        if (x < y) continue@outer
                        if (y > x) { t(LINE); return if (seven() == 7) 1 else 2 } //dead
                        if (j == 1) break@outer
                    }
                }
                if (y > x) { t(LINE); return if (seven() == 7) 3 else 4 } //live
                return 5
            """)
            pair(type, "labelledRun$type", """
                run { if (x < y) return@run }
                if (y > x) { t(LINE); return if (seven() == 7) 1 else 2 } //live
                return 3
            """)
            pair(type, "inlineLambda$type", """
                var seen = 0
                repeat(2) { i -> if (x < y) { seen++ } else if (x < y) { t(LINE); sink(if (seven() == 7) 1 else 2) } } //dead
                if (seen > 0 && x >= y) { t(LINE); return if (seven() == 7) 3 else 4 }
                return seen
            """)
            pair(type, "whenBranches$type", """
                return when {
                    x < y -> 1
                    y < x -> 2
                    x == y -> 3
                    else -> { t(LINE); if (seven() == 7) 4 else 5 } //$nanOnly
                }
            """)
            pair(type, "joinOfBranches$type", """
                if (x < y || x >= y) {
                    if (!(x < y) && !(x >= y)) { t(LINE); return if (seven() == 7) 1 else 2 } //dead
                    t(LINE); return if (seven() == 7) 3 else 4 //live
                }
                if (!(x < y) && !(x >= y)) { t(LINE); return if (seven() == 7) 5 else 6 } //$nanOnly
                return 7
            """)
            pair(type, "localFunction$type", """
                fun inner(): Int { if (x < y && y <= x) { t(LINE); return if (seven() == 7) 1 else 2 }; return 3 } //dead
                if (x < y) return 0
                return inner()
            """)
            pair(type, "capturedLambda$type", """
                val f = { if (x < y && x >= y) { t(LINE); 1 } else 2 } //dead
                if (x < y) return 9
                return f()
            """)
            pair(type, "catchCondition$type", """
                try {
                    if (x < y) throw IllegalStateException()
                    return 1
                } catch (e: IllegalStateException) {
                    if (x >= y) { t(LINE); return if (seven() == 7) 2 else 3 }
                    t(LINE); return if (seven() == 7) 4 else 5 //live
                }
            """)
        }
        single("Int", "literalWhen", """
            when (x) {
                1 -> sink(1)
                1 -> { t(LINE); sink(if (seven() == 7) 2 else 3) } //dead
                0 -> { t(LINE); sink(if (seven() == 7) 4 else 5) } //live
                else -> {}
            }
            return 6
        """)
    }

    companion object {
        fun generate() = WitnessSource().apply {
            header()
            comparisons()
            aliasesAndWidening()
            literalBounds()
            controlFlow()
            footer()
        }
    }
}
