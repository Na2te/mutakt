package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.InvocationTargetException

/** 단독 실행으로 열 수 없는 변이를 카탈로그에서 빼고 `eliminated`로 남기는지 봄. 살아 있는 변이는 그대로 남아야 함. */
class ReachabilityTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    @Test
    fun `pure short circuit keeps the outer operator and its original number`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val loader = compile("fun entered(x: Int) = if (false && x > 2) \"entered\" else \"retained\"", catalog)

        val kept = MutantCatalog.read(catalog).single()
        assertEquals("ReplaceLogical", kept.operator)
        assertTrue(kept.id.endsWith("#2"), kept.id)
        assertEquals(listOf("#0", "#1"), eliminated(dir).map { "#" + it[3].substringAfterLast('#') })

        assertEquals("retained", loader.call("entered", 3))
        activeMutant = kept.id
        assertEquals("entered", loader.call("entered", 3))
        assertEquals("retained", loader.call("entered", 0))
    }

    @Test
    fun `only the local declarations confined to the dead arm lose their gates`(@TempDir dir: File) {
        val source = """
            fun uncalled(n: Int) = if (n > 1) "hi" else "lo"
            fun choose(n: Int): String {
                if (false && n > 0) {
                    fun local(x: Int) = if (x > 4) "big" else "small"
                    class Local { fun run(x: Int) = if (x == 2) "two" else local(x) }
                    val body: (Int) -> String = { if (it < 2) "one" else Local().run(it) }
                    return body(n)
                }
                return "skip"
            }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val sites = MutantCatalog.read(catalog)
        assertEquals(listOf(1, 1, 3), sites.map { it.line })
        assertEquals(setOf(3, 4, 5, 6), eliminated(dir).map { it[2].toInt() }.toSet())
        val inputs = listOf(1, 2, 3, 5)
        assertEquals(List(4) { "skip" }, inputs.map { loader.call("choose", it) })
        activeMutant = sites.single { it.operator == "ReplaceLogical" }.id
        assertEquals(listOf("one", "two", "small", "big"), inputs.map { loader.call("choose", it) })
    }

    @Test
    fun `constant conditions drop only unreachable points and live ones keep their ids`(@TempDir dir: File) {
        val cases = listOf(
            Case("andFalse", "if (false && x > 2) sink = x + 1", ops("ReplaceLogical"), ops("NegateComparison", "ConditionalBoundary", "ReplaceArithmetic")),
            Case("constCompare", "if (1 > 2) sink = x + 1", ops("NegateComparison"), ops("ConditionalBoundary", "ReplaceArithmetic")),
            Case("notDebug", "if (!DEBUG) sink = x + 1", ops("RemoveBooleanNegation"), ops("ReplaceArithmetic")),
            Case("orTrue", "if (true || x > 2) sink = x + 1", ops("ReplaceLogical", "ReplaceArithmetic"), ops("NegateComparison", "ConditionalBoundary")),
            // Positive controls: nothing here is provably dead.
            Case("andTrue", "if (true && x > 2) sink = x + 1", ops("ReplaceLogical", "NegateComparison", "ConditionalBoundary", "ReplaceArithmetic"), ops()),
            Case("orFalse", "if (false || x > 2) sink = x + 1", ops("ReplaceLogical", "NegateComparison", "ConditionalBoundary", "ReplaceArithmetic"), ops()),
            Case("leftEvaluated", "if (x > 0 && false) sink++", ops("ReplaceLogical", "NegateComparison", "ConditionalBoundary"), ops()),
        )
        val caseFold = "fun caseFold() = \"v\${when (2) { 1 -> 1 + 8; 2 -> 2 + 7; else -> 4 }}\""
        val deadOperand = "fun deadOperand(x: Int) = \"v\${if (false && x > 2) x else 8 % 5}\""
        val many = 275
        val source = "const val DEBUG = true\nvar sink = 0\n" +
            "@Suppress(\"mutakt\") fun resetSink() { sink = 0 }\n@Suppress(\"mutakt\") fun readSink() = sink\n" +
            cases.joinToString("\n") { "fun ${it.name}(x: Int) { ${it.body} }" } + "\n$caseFold\n$deadOperand\n" +
            "fun many(x: Int): String {\n${(0 until many).joinToString("\n") { "if (false && x > $it) return \"branch $it\"" }}\n" +
            "if (x > 0) return \"last\"\nreturn \"none\"\n}"
        val catalog = File(dir, "mutants.tsv")
        val output = StringBuilder()
        val loader = compile(source, catalog, module = "audit", output = output)
        val mutants = MutantCatalog.read(catalog)
        val dropped = eliminated(dir)
        fun lineOf(prefix: String) = source.lines().indexOfFirst { it.startsWith(prefix) } + 1
        fun keptAt(line: Int) = mutants.filter { it.line == line }
        fun droppedAt(line: Int) = dropped.filter { it[2].toInt() == line }.map { it[4].substringBefore(';') }.sorted()

        for (case in cases) {
            val line = lineOf("fun ${case.name}(")
            assertEquals(case.kept, keptAt(line).map { it.operator }.sorted(), "${case.name} kept")
            assertEquals(case.dropped, droppedAt(line), "${case.name} eliminated")
        }
        // The kept operator still opens the body, which stays untouched.
        for ((name, operator) in listOf("andFalse" to "ReplaceLogical", "constCompare" to "NegateComparison", "notDebug" to "RemoveBooleanNegation")) {
            for (id in listOf(NO_MUTANT, keptAt(lineOf("fun $name(")).single { it.operator == operator }.id)) {
                activeMutant = id
                loader.call("resetSink")
                loader.call(name, 3)
                assertEquals(if (id == NO_MUTANT) 0 else 4, loader.call("readSink"), "$name $id")
            }
        }
        activeMutant = NO_MUTANT

        // Folded expressions use the same verdict: only the arm that `when (2)` can never take is dropped.
        val foldLine = lineOf("fun caseFold(")
        val foldKept = keptAt(foldLine).sortedBy { it.column }
        assertEquals(listOf("NegateEquality", "NegateEquality", "ReplaceArithmetic"), foldKept.map { it.operator }.sorted())
        val foldDropped = dropped.filter { it[2].toInt() == foldLine }
        assertEquals(listOf("ReplaceArithmetic"), foldDropped.map { it[4].substringBefore(';') })
        val droppedColumn = foldDropped.single()[4].substringAfter("column=").toInt()
        assertTrue(droppedColumn < foldKept.single { it.operator == "ReplaceArithmetic" }.column, "$droppedColumn")
        assertEquals("v9", loader.call("caseFold"))
        // Flipping `1` takes the earlier arm (1 + 8 = 9); flipping `2` falls to `else`.
        val keyIds = foldKept.filter { it.operator == "NegateEquality" }.map { it.id }
        assertEquals(listOf("v9", "v4"), keyIds.map { activeMutant = it; loader.call("caseFold") })
        activeMutant = foldKept.single { it.operator == "ReplaceArithmetic" }.id
        assertEquals("v-5", loader.call("caseFold"))
        activeMutant = NO_MUTANT

        val deadLine = lineOf("fun deadOperand(")
        assertTrue("ReplaceLogical" in keptAt(deadLine).map { it.operator })
        assertTrue(droppedAt(deadLine).containsAll(ops("NegateComparison", "ConditionalBoundary")), "${droppedAt(deadLine)}")

        // 275 dead conditions no longer use the budget, so the live comparison after them is mutated and nothing is cut.
        val start = lineOf("fun many(")
        val last = start + many + 1
        assertEquals(
            (1..many).map { start + it to "ReplaceLogical" } + listOf(last to "NegateComparison", last to "ConditionalBoundary"),
            mutants.filter { it.line in start..last }.map { it.line to it.operator },
        )
        assertEquals(2 * many, dropped.count { it[2].toInt() in start..last })
        assertEquals(emptyList<List<String>>(), File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }.filter { it[0] == "size_limit" })
        assertFalse("mutakt" in output, "$output")

        assertEquals("last", loader.call("many", 275))
        assertEquals("none", loader.call("many", 0))
        activeMutant = mutants.single { it.line == last && it.operator == "NegateComparison" }.id
        assertEquals("last", loader.call("many", 0))
        activeMutant = mutants.single { it.line == start + many }.id
        assertEquals("branch ${many - 1}", loader.call("many", many))
    }

    @Test
    fun `contradictory comparisons omit the dead body and the boundary where equality is impossible`(@TempDir dir: File) {
        val conditions = ops("NegateComparison", "NegateComparison", "ConditionalBoundary", "ConditionalBoundary", "ReplaceLogical")
        val body = "return if (x == 7) \"seven\" else \"other\""
        val functions = listOf(
            // 오른쪽을 평가할 때 x > 0이므로 <=를 <로 바꿔도 같고, 본문의 x == 7에도 도달하지 않는다.
            Fn("fun contradiction(x: Int): String { if (x > 0 && x <= 0) { $body }; return \"none\" }", conditions - "ConditionalBoundary", ops("ConditionalBoundary", "NegateEquality")),
            Fn("fun contradictionVal(n: Int): String { val x = n; if (x > 0 && x <= 0) { $body }; return \"none\" }", conditions - "ConditionalBoundary", ops("ConditionalBoundary", "NegateEquality")),
            Fn("fun contradictionLiteralFirst(x: Int): String { if (0 < x && x <= 0) { $body }; return \"none\" }", conditions - "ConditionalBoundary", ops("ConditionalBoundary", "NegateEquality")),
            // `||`로 이으면 항상 참이라 else의 본문이 죽음.
            Fn("fun tautology(x: Int): String { if (x > 0 || x <= 0) { return \"all\" } else { $body } }", conditions, ops("NegateEquality")),
            // 양성 대조군: 둘 다 참일 수 있는 구간, 뒤집힌 비교, 중첩, Int의 양 끝과 그 이웃 구간.
            Fn("fun neighbor(x: Int): String { if (x > 0 && x < 10) { $body }; return \"none\" }", conditions + "NegateEquality", ops()),
            Fn("fun reversed(x: Int): String { if (10 > x && 0 < x) { return \"in\" }; return \"out\" }", conditions, ops()),
            Fn("fun nested(x: Int): String { if (x > 0) { if (x < 10) { return \"in\" } }; return \"out\" }", conditions - "ReplaceLogical", ops()),
            Fn("fun maxBoundary(x: Int): String { if (x >= Int.MAX_VALUE && x <= Int.MAX_VALUE) { return \"in\" }; return \"out\" }", conditions, ops()),
            Fn("fun minBoundary(x: Int): String { if (x <= Int.MIN_VALUE && x >= Int.MIN_VALUE) { return \"in\" }; return \"out\" }", conditions, ops()),
            Fn("fun maxNeighbor(x: Int): String { if (x >= 2147483646 && x <= Int.MAX_VALUE) { return \"in\" }; return \"out\" }", conditions, ops()),
            Fn("fun minNeighbor(x: Int): String { if (x >= Int.MIN_VALUE && x <= -2147483647) { return \"in\" }; return \"out\" }", conditions, ops()),
            // 서로 다른 변수, 읽을 때마다 값이 바뀌는 getter, 사이에 호출이 바꾸는 `var`는 실행될 수 있음.
            Fn("fun twoVars(x: Int, y: Int): String { if (x > 0 && y <= 0) { return \"in\" }; return \"out\" }", conditions, ops()),
            Fn("fun getter(): String { if (alt > 0 && alt <= 0) { return \"in\" }; return \"out\" }", conditions, ops()),
            Fn("fun reread(): String { v = 1; if (v > 0 && bump() && v <= 0) { return \"in\" }; return \"out\" }", conditions + "ReplaceLogical", ops()),
            // 왼쪽 호출은 원래대로 평가함. 죽은 것은 본문뿐임.
            Fn("fun effectFalse(x: Int): String { if (effect() && false) { $body }; return \"none\" }", ops("ReplaceLogical"), ops("NegateEquality")),
            Fn("fun boomFalse(x: Int): String { if (boom() && false) { $body }; return \"none\" }", ops("ReplaceLogical"), ops("NegateEquality")),
        )
        val source = """
            var v = 0
            var flip = false
            val trace = StringBuilder()
            val alt: Int @Suppress("mutakt") get() { flip = !flip; return if (flip) 1 else 0 }
            @Suppress("mutakt") fun bump(): Boolean { v = 0; return true }
            @Suppress("mutakt") fun effect(): Boolean { trace.append("E"); return true }
            @Suppress("mutakt") fun boom(): Boolean { trace.append("B"); throw IllegalStateException("boom") }
            @Suppress("mutakt") fun resetTrace() { trace.clear() }
            @Suppress("mutakt") fun getTraceText() = trace.toString()
        """.trimIndent() + "\n" + functions.joinToString("\n") { it.source }
        // 첫 함수가 `#0`부터 받도록 보조 함수는 모두 suppress함.
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val mutants = MutantCatalog.read(catalog)
        val dropped = eliminated(dir)
        fun lineOf(name: String) = source.lines().indexOfFirst { it.startsWith("fun $name(") } + 1
        fun keptAt(name: String) = mutants.filter { it.line == lineOf(name) }
        fun droppedAt(name: String) = dropped.filter { it[2].toInt() == lineOf(name) }.map { it[4].substringBefore(';') }.sorted()

        for (fn in functions) {
            assertEquals(fn.kept, keptAt(fn.name).map { it.operator }.sorted(), "${fn.name} kept")
            assertEquals(fn.dropped, droppedAt(fn.name), "${fn.name} eliminated")
        }
        fun number(id: String) = "#" + id.substringAfterLast('#')
        assertEquals(listOf("#0", "#1", "#2", "#4"), keptAt("contradiction").map { number(it.id) }.sorted())
        assertEquals(listOf("#3", "#5"), dropped.filter { it[2].toInt() == lineOf("contradiction") }.map { number(it[3]) }.sorted())
        fun logical(name: String) = keptAt(name).first { it.operator == "ReplaceLogical" }
        assertEquals("#4", number(logical("contradiction").id))

        // `||`로 바꾼 #4만 본문을 열고, 본문은 그대로임. 평소에는 본문에 들어가지 않음.
        for (name in listOf("contradiction", "contradictionVal", "contradictionLiteralFirst")) {
            activeMutant = NO_MUTANT
            assertEquals(listOf("none", "none", "none"), listOf(7, 3, 0).map { loader.call(name, it) }, name)
            activeMutant = logical(name).id
            assertEquals(listOf("seven", "other", "other"), listOf(7, 3, 0).map { loader.call(name, it) }, name)
        }
        assertEquals("all", loader.call("tautology", 7))
        activeMutant = logical("tautology").id
        assertEquals(listOf("seven", "other"), listOf(7, 3).map { loader.call("tautology", it) })
        activeMutant = NO_MUTANT

        // 실행될 수 있는 조건은 평소에도 본문에 들어감.
        val live = mapOf(
            "neighbor" to listOf(7 to "seven", 10 to "none"), "reversed" to listOf(5 to "in", 10 to "out"),
            "nested" to listOf(5 to "in", 10 to "out"), "maxBoundary" to listOf(Int.MAX_VALUE to "in", Int.MAX_VALUE - 1 to "out"),
            "minBoundary" to listOf(Int.MIN_VALUE to "in", Int.MIN_VALUE + 1 to "out"),
            "maxNeighbor" to listOf(Int.MAX_VALUE - 1 to "in", Int.MAX_VALUE - 2 to "out"),
            "minNeighbor" to listOf(Int.MIN_VALUE + 1 to "in", Int.MIN_VALUE + 2 to "out"),
        )
        for ((name, rows) in live) for ((x, expected) in rows) assertEquals(expected, loader.call(name, x), "$name $x")
        assertEquals("in", loader.call("twoVars", 1, 0))
        assertEquals(listOf("in", "in"), List(2) { loader.call("getter") })
        assertEquals("in", loader.call("reread"))

        // `effect() && false`: 호출은 한 번 평가되고, 바깥 `||`만 본문을 엶. 던지는 호출은 어느 경우에도 던짐.
        fun observe(name: String, x: Int): Pair<Any?, Any?> {
            loader.call("resetTrace")
            val result = try { loader.call(name, x) } catch (e: InvocationTargetException) { e.targetException.javaClass.name }
            return result to loader.call("getTraceText")
        }
        assertEquals("none" to "E", observe("effectFalse", 7))
        assertEquals("java.lang.IllegalStateException" to "B", observe("boomFalse", 7))
        for (name in listOf("effectFalse", "boomFalse")) {
            activeMutant = logical(name).id
            val expected = if (name == "effectFalse") "seven" to "E" else "java.lang.IllegalStateException" to "B"
            assertEquals(expected, observe(name, 7), name)
        }
    }

    @Test
    fun `long bounds and IEEE comparisons keep exactly the reachable branch bodies`(@TempDir dir: File) {
        val source = """
            fun atMax(n: Long, flag: Int): String {
                if (n >= Long.MAX_VALUE && n != Long.MAX_VALUE) {
                    return if (flag == 7) "yes" else "no" // dead maximum
                }
                return "base"
            }
            fun atMin(n: Long, flag: Int): String {
                if (n < Long.MIN_VALUE || n > Long.MIN_VALUE) return "base"
                return if (flag == 7) "yes" else "no" // live minimum
            }
            fun contradictory(n: Float, flag: Int): String {
                if (n > -0.0f && n <= 0.0f) {
                    return if (flag == 7) "yes" else "no" // dead float
                }
                return "base"
            }
            fun unordered(n: Double, flag: Int): String {
                if (n <= -0.0 || 0.0 < n) return "ordered" else {
                    return if (flag == 7) "yes" else "no" // live NaN
                }
            }
            fun nested(n: Int, flag: Int): String {
                if (n != 3 && n == 3) {
                    return if (flag == 7) "yes" else "no" // dead equality
                }
                while (n > 0 && n <= 0) {
                    return if (flag == 7) "yes" else "no" // dead while
                }
                do {
                    if (flag == 7) return "yes" // live do
                } while (n > 0 && n <= 0)
                return "base"
            }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog, arguments = listOf("-Xverify-ir=error"))
        val kept = MutantCatalog.read(catalog).filter { it.operator == "NegateEquality" }.associateBy { it.line }
        val removed = eliminated(dir).filter { it[4].startsWith("NegateEquality;") }.map { it[2].toInt() }.toSet()
        source.lines().forEachIndexed { index, line ->
            if ("// dead" in line || "// live" in line) {
                assertEquals("// live" in line, index + 1 in kept, line)
                assertEquals("// dead" in line, index + 1 in removed, line)
            }
        }
        assertEquals("base", loader.call("atMax", Long.MAX_VALUE, 7))
        assertEquals("yes", loader.call("atMin", Long.MIN_VALUE, 7))
        for (n in listOf(Float.NaN, -0.0f, 0.0f, Float.POSITIVE_INFINITY)) {
            assertEquals("base", loader.call("contradictory", n, 7))
        }
        assertEquals("yes", loader.call("unordered", Double.NaN, 7))
        for (n in listOf(Double.NEGATIVE_INFINITY, -0.0, 0.0, Double.POSITIVE_INFINITY)) {
            assertEquals("ordered", loader.call("unordered", n, 7))
        }
        assertEquals("yes", loader.call("nested", 3, 7))
        activeMutant = kept.getValue(source.lines().indexOfFirst { "// live NaN" in it } + 1).id
        assertEquals("no", loader.call("unordered", Double.NaN, 7))
    }

    private class Fn(val source: String, kept: List<String>, dropped: List<String>) {
        val name = source.substringAfter("fun ").substringBefore("(")
        val kept = kept.sorted()
        val dropped = dropped.sorted()
    }

    private data class Case(val name: String, val body: String, val kept: List<String>, val dropped: List<String>)

    private fun ops(vararg names: String) = names.sorted()

    /** `scope.tsv`의 `eliminated` 행: kind, file, line, id, `operator;column=N`. */
    private fun eliminated(dir: File) =
        File(dir, SCOPE_FILE_NAME).readLines().drop(1).map { it.split('\t') }.filter { it[0] == "eliminated" }
}
