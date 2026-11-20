package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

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
            Case("constCompare", "if (1 > 2) sink = x + 1", ops("NegateComparison", "ConditionalBoundary"), ops("ReplaceArithmetic")),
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

    private data class Case(val name: String, val body: String, val kept: List<String>, val dropped: List<String>)

    private fun ops(vararg names: String) = names.sorted()

    /** `scope.tsv`의 `eliminated` 행: kind, file, line, id, `operator;column=N`. */
    private fun eliminated(dir: File) =
        File(dir, SCOPE_FILE_NAME).readLines().drop(1).map { it.split('\t') }.filter { it[0] == "eliminated" }
}
