package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ComparisonReachabilityTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    @Test
    fun `finite extremes infinities and negative fractions keep their reachable returns`(@TempDir dir: File) {
        fun function(type: String, lower: String, upper: String) = """
            fun edges$type(x: $type, marker: Int): Int {
                if (x == $type.MAX_VALUE) return marker + 1
                if (x == $type.POSITIVE_INFINITY) return marker + 2
                if (x == -$type.MAX_VALUE) return marker + 3
                if (x == $type.NEGATIVE_INFINITY) return marker + 4
                if (x > $lower && x < $upper) return marker + 5
                return marker + 6
            }
        """.trimIndent()
        val inputs = listOf(
            "edgesFloat" to listOf(Float.MAX_VALUE, Float.POSITIVE_INFINITY, -Float.MAX_VALUE, Float.NEGATIVE_INFINITY, -1.5f, Float.NaN),
            "edgesDouble" to listOf(Double.MAX_VALUE, Double.POSITIVE_INFINITY, -Double.MAX_VALUE, Double.NEGATIVE_INFINITY, -1.5, Double.NaN),
        )
        val source = function("Float", "-2f", "-1f") + "\n" + function("Double", "-2.0", "-1.0")
        val catalog = File(dir, "mutants.tsv")
        val compiled = compile(source, catalog)
        val lines = source.lines().mapIndexedNotNull { i, line -> (i + 1).takeIf { "return marker +" in line } }
        val sites = MutantCatalog.read(catalog)
        val sums = sites.filter { it.operator == "ReplaceArithmetic" }.sortedBy { it.line }
        assertEquals(lines, sums.map { it.line })
        assertEquals(lines, sites.filter { it.operator == "ZeroReturn" }.map { it.line }.sorted())
        for ((precision, entry) in inputs.withIndex()) {
            val (name, values) = entry
            for ((index, value) in values.withIndex()) {
                val term = index + 1
                activeMutant = NO_MUTANT
                assertEquals(7 + term, compiled.call(name, value, 7), "$name($value)")
                activeMutant = sums[precision * values.size + index].id
                assertEquals(7 - term, compiled.call(name, value, 7), "$name($value)")
            }
        }
    }

    @Test
    fun `sixteen disjoint integer ranges retain the holes left by early returns`(@TempDir dir: File) {
        val source = buildString {
            for (holes in listOf(14, 15)) {
                appendLine("fun after$holes(x: Int, marker: Int): Int {")
                for (key in 2..(2 * holes) step 2) appendLine("    if (x == $key) return -1")
                appendLine("    if (x == 2) return marker + 11")
                appendLine("    return marker + 12")
                appendLine("}")
            }
        }
        val catalog = File(dir, "mutants.tsv")
        val measured = compile(source, catalog)
        val unreachable = source.lines().mapIndexedNotNull { i, line -> (i + 1).takeIf { "return marker + 11" in line } }
        val reachable = source.lines().mapIndexedNotNull { i, line -> (i + 1).takeIf { "return marker + 12" in line } }
        val sites = MutantCatalog.read(catalog)
        for (operator in listOf("ZeroReturn", "ReplaceArithmetic")) {
            assertEquals(emptyList<Int>(), sites.filter { it.operator == operator && it.line in unreachable }.map { it.line })
        }
        val additions = sites.filter { it.operator == "ReplaceArithmetic" }.sortedBy { it.line }
        assertEquals(reachable, additions.map { it.line })
        for ((index, name) in listOf("after14", "after15").withIndex()) {
            activeMutant = NO_MUTANT
            assertEquals(-1, measured.call(name, 2, 7))
            assertEquals(19, measured.call(name, 3, 7))
            activeMutant = additions[index].id
            assertEquals(-1, measured.call(name, 2, 7))
            assertEquals(-5, measured.call(name, 3, 7))
        }
    }

    @Test
    fun `overlapping and adjacent branches preserve gaps when their union has sixteen ranges`(@TempDir dir: File) {
        // The first branch admits 0..1. The second admits start..2 and the fifteen even values 4..32.
        val source = buildString {
            for (start in 1..2) {
                appendLine("fun join$start(first: Boolean, x: Int, marker: Int): Int {")
                appendLine("    if (first) {")
                appendLine("        if (x < 0 || x > 1) return -1")
                appendLine("    } else {")
                appendLine("        if (x < $start || x > 32) return -1")
                for (odd in 3..31 step 2) appendLine("        if (x == $odd) return -1")
                appendLine("    }")
                appendLine("    if (x == 3) return marker + 11")
                appendLine("    return marker + 12")
                appendLine("}")
            }
        }
        val catalog = File(dir, "mutants.tsv")
        val compiled = compile(source, catalog)
        val additions = MutantCatalog.read(catalog).filter { it.operator == "ReplaceArithmetic" }.sortedBy { it.line }
        val reachable = source.lines().mapIndexedNotNull { i, line -> (i + 1).takeIf { "return marker + 12" in line } }
        assertEquals(reachable, additions.map { it.line })
        for ((index, mutant) in additions.withIndex()) {
            val name = "join${index + 1}"
            activeMutant = NO_MUTANT
            assertEquals(-1, compiled.call(name, false, 3, 7))
            assertEquals(19, compiled.call(name, true, 1, 7))
            assertEquals(19, compiled.call(name, false, 2, 7))
            activeMutant = mutant.id
            assertEquals(-1, compiled.call(name, false, 3, 7))
            assertEquals(-5, compiled.call(name, false, 4, 7))
        }
    }

    @Test
    fun `a finally block preserves both single-point and wider range intersections`(@TempDir dir: File) {
        val source = """
            fun meetingAtOne(x: Int, marker: Int): Int {
                try { if (x < 3) return -1 } finally { if (x > 3) return -2 }
                return marker + 11
            }
            fun meetingAcrossThree(x: Int, marker: Int): Int {
                try { if (x < 2) return -1 } finally { if (x > 4) return -2 }
                return marker + 12
            }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val measured = compile(source, catalog)
        val hand = compile(source.replace("marker +", "marker -"), enabled = false)
        val tails = MutantCatalog.read(catalog).filter { it.line == 3 || it.line == 7 }
        for (operator in listOf("ZeroReturn", "ReplaceArithmetic")) {
            assertEquals(listOf(3, 7), tails.filter { it.operator == operator }.map { it.line }.sorted())
        }
        for ((line, name) in listOf(3 to "meetingAtOne", 7 to "meetingAcrossThree")) {
            activeMutant = tails.single { it.line == line && it.operator == "ReplaceArithmetic" }.id
            for (x in 1..5) assertEquals(hand.call(name, x, 7), measured.call(name, x, 7), "$name($x)")
        }
    }

    @Test
    fun `pair comparisons preserve reachable arms at the largest ordered value and at NaN`(@TempDir dir: File) {
        val source = """
            fun longMax(x: Long, y: Long, marker: Int): Int {
                if (x == Long.MAX_VALUE && x > y) return marker + 11
                return marker + 12
            }
            fun infinity(x: Double, y: Double, marker: Int): Int {
                if (x == Double.POSITIVE_INFINITY && x > y) return marker + 13
                return marker + 14
            }
            fun unordered(x: Double, y: Double, marker: Int): Int {
                if (x == x || y != 1.0) return marker + 15
                if (x != y) return marker + 16
                return marker + 17
            }
            fun finite(x: Double, y: Double, marker: Int): Int {
                if (x != 1.0 || y != 1.0) return marker + 18
                if (x != y) return marker + 19
                return marker + 20
            }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val plain = compile(source, enabled = false)
        val measured = compile(source, catalog)
        val edited = compile(source.replace("marker +", "marker -"), enabled = false)
        data class Witness(val name: String, val x: Number, val y: Number, val result: Int)
        val infinity = Double.POSITIVE_INFINITY
        val witnesses = listOf(
            Witness("longMax", Long.MAX_VALUE, 0L, 11), Witness("longMax", Long.MAX_VALUE, Long.MAX_VALUE, 12),
            Witness("infinity", infinity, 0.0, 13), Witness("infinity", infinity, infinity, 14),
            Witness("unordered", 1.0, 1.0, 15), Witness("unordered", Double.NaN, 1.0, 16),
            Witness("finite", Double.NaN, 1.0, 18), Witness("finite", 1.0, 1.0, 20),
        )
        fun line(result: Int) = source.lines().indexOfFirst { it.endsWith("marker + $result") } + 1
        val sums = MutantCatalog.read(catalog).filter { it.operator == "ReplaceArithmetic" }.associateBy { it.line }
        assertEquals(witnesses.map { line(it.result) }.toSet(), sums.keys)
        for ((name, x, y, result) in witnesses) {
            activeMutant = NO_MUTANT
            assertEquals(result, plain.call(name, x, y, 0))
            assertEquals(result, measured.call(name, x, y, 0))
            activeMutant = sums.getValue(line(result)).id
            assertEquals(-result, edited.call(name, x, y, 0))
            assertEquals(-result, measured.call(name, x, y, 0))
        }
    }

    @Test
    fun `a comparison with a literal NaN cannot reach its true branch`(@TempDir dir: File) {
        val source = """
            const val NAN = Double.NaN
            fun greater(x: Double, marker: Int): Int {
                if (x > NAN) return marker + 11
                return marker + 12
            }
            fun atMost(x: Double, marker: Int): Int {
                val nan = NAN
                if (nan <= x) return marker + 13
                return marker + 14
            }
            fun equal(x: Float, marker: Int): Int {
                if (x == Float.NaN) return marker + 15
                return marker + 16
            }
            fun finite(x: Double, marker: Int): Int {
                if (x > 1.0) return marker + 17
                return marker + 18
            }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val compiled = compile(source, catalog)
        val sums = MutantCatalog.read(catalog).filter { it.operator == "ReplaceArithmetic" }.map { it.line }
        val live = listOf(12, 14, 16, 17, 18).map { term -> source.lines().indexOfFirst { it.endsWith("marker + $term") } + 1 }
        assertEquals(live, sums.sorted())

        assertEquals(12, compiled.call("greater", Double.POSITIVE_INFINITY, 0))
        assertEquals(14, compiled.call("atMost", Double.NEGATIVE_INFINITY, 0))
        assertEquals(16, compiled.call("equal", Float.NaN, 0))
        assertEquals(17, compiled.call("finite", 2.0, 0))
        assertEquals(18, compiled.call("finite", 1.0, 0))
    }

    @Test
    fun `composed orderings include exactly the outcomes possible for three IEEE operands`() {
        fun compare(a: Double, b: Double) = when {
            a < b -> OrderMask.LESS
            a > b -> OrderMask.GREATER
            a == b -> OrderMask.EQUAL
            else -> OrderMask.UNORDERED
        }
        // Three ordered ranks cover every strict ordering of a triple; NaN may be at any position.
        val values = listOf(-1.0, 0.0, 1.0, Double.NaN)
        for (first in 0..OrderMask.ALL) for (second in 0..OrderMask.ALL) {
            var observed = 0
            for (a in values) for (b in values) for (c in values) {
                if (first and compare(a, b) != 0 && second and compare(b, c) != 0) {
                    observed = observed or compare(a, c)
                }
            }
            assertEquals(observed, OrderMask.compose(first, second), "first=$first second=$second")
        }
    }

    @Test
    fun `every pair of primitive comparisons keeps exactly the arms plain Kotlin can enter`(@TempDir dir: File) {
        val operators = listOf("<", "<=", "==", "!=", ">=", ">")
        val inputs = mapOf(
            "Int" to listOf<Pair<Any, Any>>(Int.MIN_VALUE to Int.MAX_VALUE, 7 to 7, Int.MAX_VALUE to Int.MIN_VALUE),
            "Double" to listOf(
                Double.NEGATIVE_INFINITY to Double.POSITIVE_INFINITY, -0.0 to 0.0, 1.0 to -1.0,
                Double.NaN to 0.0, 0.0 to Double.NaN, Double.NaN to Double.NaN,
            ),
        )
        val cases = buildList {
            for (type in inputs.keys) for (first in operators) for (second in operators) {
                for (join in listOf("&&", "||")) for (right in listOf("x $second y", "y $second x")) {
                    add(type to "x $first y $join $right")
                }
            }
        }
        val source = cases.mapIndexed { i, (type, condition) -> """
            fun f$i(x: $type, y: $type, marker: Int): String = if ($condition) {
                if (marker == 7) "yes" else "yes flipped"
            } else {
                if (marker == 7) "no" else "no flipped"
            }
        """.trimIndent() }.joinToString("\n")
        val catalog = File(dir, "mutants.tsv")
        val regular = compile(source, enabled = false).loadClass("SourceKt").declaredMethods.associateBy { it.name }
        val instrumented = compile(source, catalog, arguments = listOf("-Xverify-ir=error"))
            .loadClass("SourceKt").declaredMethods.associateBy { it.name }
        val byLine = MutantCatalog.read(catalog).groupBy { it.line }
        val removed = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }
            .filter { it[0] == "eliminated" }.map { it[2].toInt() }.toSet()
        for ((i, case) in cases.withIndex()) {
            val pairs = inputs.getValue(case.first)
            val original = regular.getValue("f$i")
            val compiled = instrumented.getValue("f$i")
            val expected = pairs.map { (x, y) -> original.invoke(null, x, y, 7) }
            activeMutant = NO_MUTANT
            assertEquals(expected, pairs.map { (x, y) -> compiled.invoke(null, x, y, 7) }, case.toString())
            for ((line, arm) in listOf(i * 5 + 2 to "yes", i * 5 + 4 to "no")) {
                val reachable = arm in expected
                val sites = byLine[line].orEmpty()
                assertEquals(if (reachable) listOf("NegateEquality") else emptyList(), sites.map { it.operator }, "$case $arm")
                assertEquals(!reachable, line in removed, "$case $arm")
                if (reachable) {
                    activeMutant = sites.single().id
                    assertEquals(expected.map { if (it == arm) "$arm flipped" else it },
                        pairs.map { (x, y) -> compiled.invoke(null, x, y, 7) }, "$case $arm")
                }
            }
        }
    }

    @Test
    fun `an integral boundary is omitted only when equality is impossible at that comparison`(@TempDir dir: File) {
        val source = """
            fun strict(x: Int, y: Long): Boolean {
                if (x.toLong() < y) return y <= x.toLong() // different
                return false
            }
            fun sameChar(x: Char, y: Char): Boolean {
                if (x <= y) return y <= x // can be equal
                return false
            }
            fun narrowed(x: Int): Boolean {
                if (x > Short.MAX_VALUE) return x.toShort() <= 0 // can be zero after narrowing
                return false
            }
            fun unordered(x: Double, y: Double): Boolean {
                if (x < y) return y <= x // IEEE comparison
                return false
            }
        """.trimIndent()
        val catalog = File(dir, "bounds.tsv")
        val compiled = compile(source, catalog)
        val mutants = MutantCatalog.read(catalog)
        val eliminated = File(dir, SCOPE_FILE_NAME).readLines().drop(1).map { it.split('\t') }
        fun line(tag: String) = source.lines().indexOfFirst { it.endsWith("// $tag") } + 1
        // 반환하는 비교의 연산자 자리. 목록의 열은 연산자를 가리킴.
        fun right(tag: String) = source.lines()[line(tag) - 1].let { text ->
            text.indexOf(" <= ", text.indexOf("return ")) + 2
        }
        fun boundary(tag: String) = mutants.single {
            it.operator == "ConditionalBoundary" && it.line == line(tag) && it.column == right(tag)
        }.id
        val tag = "different"
        assertTrue(mutants.none { it.operator == "ConditionalBoundary" && it.line == line(tag) && it.column == right(tag) })
        assertTrue(eliminated.any { it[0] == "eliminated" && it[2] == line(tag).toString() &&
            it[4] == "ConditionalBoundary;column=${right(tag)}" })
        assertEquals(false, compiled.call("strict", Int.MIN_VALUE, Long.MAX_VALUE))
        assertEquals(true, compiled.call("sameChar", 'a', 'a'))
        activeMutant = boundary("can be equal")
        assertEquals(false, compiled.call("sameChar", 'a', 'a'))
        activeMutant = NO_MUTANT
        assertEquals(true, compiled.call("narrowed", 65536))
        activeMutant = boundary("can be zero after narrowing")
        assertEquals(false, compiled.call("narrowed", 65536))
        activeMutant = boundary("IEEE comparison")
        assertEquals(false, compiled.call("unordered", Double.NaN, 0.0))
    }

    @Test
    fun `relations follow aliases nested paths and intervening stable values`(@TempDir dir: File) {
        val source = """
            fun cycle(x: Long, y: Long, z: Long, marker: Int): String {
                val start = x
                if (start < y && y <= z) {
                    while (z <= x) return if (marker == 7) "yes" else "no" // dead
                }
                return "base"
            }
            fun equal(x: Int, y: Int, z: Int, marker: Int): String {
                if (x == y && y != z && z == x) return if (marker == 7) "yes" else "no" // dead
                return "base"
            }
            fun either(x: Int, y: Int, marker: Int): String {
                if ((x < y || y < x) && x == y) return if (marker == 7) "yes" else "no" // dead
                return "base"
            }
            fun bounds(x: Int, y: Int, marker: Int): String {
                if (x < y && x >= 0 && y <= 0) return if (marker == 7) "yes" else "no" // dead
                if (x <= 0 && y >= 0 && x >= y) return if (marker == 7) "yes" else "no" // live
                return "base"
            }
            fun different(x: Int, y: Int, z: Int, marker: Int): String {
                if (x < y && x >= z) return if (marker == 7) "yes" else "no" // live
                return "base"
            }
            fun unordered(x: Float, y: Float, z: Float, marker: Int): String {
                if (!(x < y) && !(y <= z) && x < z) return if (marker == 7) "yes" else "no" // live
                if (x < y && y <= z && !(x < z)) return if (marker == 7) "yes" else "no" // dead
                return "base"
            }
            fun bytes(x: Byte, y: Byte, marker: Int): String {
                if (x < y && y <= x) return if (marker == 7) "yes" else "no" // dead
                return "base"
            }
            fun shorts(x: Short, y: Short, marker: Int): String {
                if (x < y && y <= x) return if (marker == 7) "yes" else "no" // dead
                return "base"
            }
            fun chars(x: Char, y: Char, marker: Int): String {
                if (x < y && y <= x) return if (marker == 7) "yes" else "no" // dead
                return "base"
            }
            fun booleans(x: Boolean, y: Boolean, marker: Int): String {
                if (x == y && y != x) return if (marker == 7) "yes" else "no" // dead
                return "base"
            }
            fun narrowed(x: Int, y: Int, marker: Int): String {
                if (x.toByte().toInt() < y && x >= y) return if (marker == 7) "yes" else "no" // live
                return "base"
            }
            fun totalOrder(x: Double, y: Double, marker: Int): String {
                if (x.compareTo(y) < 0 && x == y) return if (marker == 7) "yes" else "no" // live
                return "base"
            }
            class Low : Comparable<Low> { override fun compareTo(other: Low) = -1 }
            fun overloaded(marker: Int): String {
                val x = Low()
                val y = Low()
                if (x < y && y <= x) return if (marker == 7) "yes" else "no" // live
                return "base"
            }
            class Changing {
                private var n = 0
                val next: Int @Suppress("mutakt") get() = n++
            }
            fun changing(x: Int, marker: Int): String {
                val c = Changing()
                if (c.next < x && c.next >= x) return if (marker == 7) "yes" else "no" // live
                var v = 0
                if (v < x) {
                    v = x
                    if (v >= x) return if (marker == 7) "changed" else "other" // live
                }
                return "base"
            }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val compiled = compile(source, catalog, arguments = listOf("-Xverify-ir=error"))
        val kept = MutantCatalog.read(catalog).filter { it.operator == "NegateEquality" }.map { it.line to it.column }.toSet()
        val removed = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }
            .filter { it[0] == "eliminated" && it[4].startsWith("NegateEquality;column=") }
            .map { it[2].toInt() to it[4].substringAfter("column=").toInt() }.toSet()
        source.lines().forEachIndexed { index, line ->
            if ("// dead" in line || "// live" in line) {
                val position = index + 1 to line.indexOf("marker ==") + "marker ".length + 1
                assertEquals("// live" in line, position in kept, line)
                assertEquals("// dead" in line, position in removed, line)
            }
        }
        assertEquals("base", compiled.call("cycle", Long.MIN_VALUE, 0L, Long.MAX_VALUE, 7))
        assertEquals("yes", compiled.call("bounds", 0, 0, 7))
        assertEquals("yes", compiled.call("different", 0, 1, 0, 7))
        assertEquals("yes", compiled.call("unordered", -1f, Float.NaN, 1f, 7))
        assertEquals("yes", compiled.call("narrowed", 256, 1, 7))
        assertEquals("yes", compiled.call("totalOrder", -0.0, 0.0, 7))
        assertEquals("yes", compiled.call("overloaded", 7))
        assertEquals("yes", compiled.call("changing", 1, 7))
        assertEquals("changed", compiled.call("changing", 2, 7))
        val outer = MutantCatalog.read(catalog).first { it.line == 3 && it.operator == "ReplaceLogical" }
        activeMutant = outer.id
        assertEquals("yes", compiled.call("cycle", 7L, 3L, 5L, 7))
    }

    @Test
    fun `guard exits preserve facts only on paths that continue`(@TempDir dir: File) {
        val source = """
            fun early(x: Int, y: Int, marker: Int): String {
                if (x < y) return "early"
                if (y > x) return if (marker == 7) "yes" else "no" // dead
                return "end"
            }
            fun throwing(x: Int, y: Int, marker: Int): String {
                if (x >= y) { val message = "stop"; throw IllegalArgumentException(message) }
                if (y <= x) return if (marker == 7) "yes" else "no" // dead
                return "end"
            }
            fun caught(x: Int, y: Int, marker: Int): String {
                try { if (x >= y) throw IllegalArgumentException() } catch (e: IllegalArgumentException) {}
                if (y <= x) return if (marker == 7) "yes" else "no" // live
                return "end"
            }
            fun loops(x: Int, y: Int, marker: Int): String {
                var n = 3
                while (n-- > 0) {
                    if (x < y) continue
                    if (y > x) return if (marker == 7) "yes" else "no" // dead
                    break
                }
                if (y > x) return if (marker == 7) "yes" else "no" // live
                return "end"
            }
            fun labelled(x: Int, y: Int, marker: Int): String {
                run { if (x < y) return@run }
                if (y > x) return if (marker == 7) "yes" else "no" // live
                return "end"
            }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val compiled = compile(source, catalog, arguments = listOf("-Xverify-ir=error"))
        val sites = MutantCatalog.read(catalog)
        val removed = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }
            .filter { it[0] == "eliminated" && it[4].startsWith("NegateEquality;") }
            .map { it[2].toInt() }.toSet()
        source.lines().forEachIndexed { i, line ->
            if ("marker ==" in line) {
                assertEquals("// live" in line, sites.any { it.line == i + 1 && it.operator == "NegateEquality" }, line)
                assertEquals("// dead" in line, i + 1 in removed, line)
            }
        }
        assertEquals("end", compiled.call("early", 7, 1, 7))
        assertEquals("early", compiled.call("early", 1, 7, 7))
        assertEquals("end", compiled.call("throwing", 1, 7, 7))
        assertEquals("yes", compiled.call("caught", 7, 1, 7))
        assertEquals("yes", compiled.call("loops", 1, 7, 7))
        assertEquals("yes", compiled.call("labelled", 1, 7, 7))
        activeMutant = sites.single { it.line == 2 && it.operator == "NegateComparison" }.id
        assertEquals("yes", compiled.call("early", 1, 7, 7))
    }

    @Test
    fun `unreachable pair bodies do not displace later live sites from the method budget`(@TempDir dir: File) {
        val count = 130
        val source = buildString {
            appendLine("fun many(x: Int, y: Int, marker: Int): String {")
            repeat(count) { i ->
                appendLine("if (x < y && x >= y) return if (marker == $i) \"hit\" else \"miss\"")
            }
            appendLine("return if (marker > 0) \"positive\" else \"nonpositive\"")
            appendLine("}")
        }
        val catalog = File(dir, "mutants.tsv")
        val compiled = compile(source, catalog)
        val sites = MutantCatalog.read(catalog)
        val scope = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }
        assertEquals(count, scope.count { it[0] == "eliminated" && it[4].startsWith("NegateEquality;") })
        assertTrue(scope.none { it[0] == "size_limit" })
        val last = sites.filter { it.line == count + 2 }
        assertEquals(listOf("NegateComparison", "ConditionalBoundary"), last.map { it.operator })
        assertEquals("nonpositive", compiled.call("many", 1, 7, 0))
        activeMutant = last.single { it.operator == "ConditionalBoundary" }.id
        assertEquals("positive", compiled.call("many", 1, 7, 0))
    }
}
