package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.InvocationTargetException

class FoldedExpressionTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    @Test
    fun `a failed constant evaluation preserves the exception before replacing a return value`(@TempDir dir: File) {
        val source = """
            @Suppress("DIVISION_BY_ZERO")
            fun sample(): Int = 42 / 0
        """
        val catalog = File(dir, "mutants.tsv")
        val ordinary = compile(source, enabled = false)
        val instrumented = compile(source, catalog)
        fun failure(loader: ClassLoader) =
            assertThrows(InvocationTargetException::class.java) { loader.call("sample") }.cause?.javaClass
        assertEquals(ArithmeticException::class.java, failure(ordinary))
        assertEquals(failure(ordinary), failure(instrumented))
        activeMutant = MutantCatalog.read(catalog).single { it.operator == "ZeroReturn" }.id
        assertEquals(ArithmeticException::class.java, failure(instrumented))
    }

    // 2.5 builds some logical and conditional templates at runtime. Check whether the ordinary
    // compiler reuses the reference as well as the actual text of the hand-edited expression.
    private fun assertStringResult(label: String, ordinary: () -> Any?, instrumented: () -> Any?) {
        val expected = ordinary()
        val actual = instrumented()
        assertEquals(expected, actual, label)
        if (expected === ordinary()) {
            assertSame(expected, actual, label)
            assertSame(actual, instrumented(), label)
        } else {
            assertNotSame(actual, instrumented(), label)
        }
    }

    @Test
    fun `only reachable source points consume the method budget`(@TempDir dir: File) {
        val source = buildString {
            appendLine("var sink = \"\"")
            appendLine("fun sample(x: Int): String {")
            repeat(501) { appendLine("    sink = \"v\${if (false) 1 + 2 else 0}\"") }
            repeat(250) { appendLine("    sink = \"v\${1 <= 1}\"") }
            appendLine("    return (x + 1).toString()")
            appendLine("}")
        }
        val catalog = File(dir, "budget.tsv")
        val loader = compile(source, catalog)
        val mutants = MutantCatalog.read(catalog)
        assertEquals(mapOf("NegateComparison" to 250, "ConditionalBoundary" to 250, "ReplaceArithmetic" to 1),
            mutants.groupingBy { it.operator }.eachCount())
        assertFalse(File(dir, SCOPE_FILE_NAME).readLines().any { it.startsWith("size_limit\t") })
        assertEquals("4", loader.call("sample", 3))
        activeMutant = mutants.single { it.operator == "ReplaceArithmetic" }.id
        assertEquals("2", loader.call("sample", 3))
    }

    @Test
    fun `folded additions count toward the method limit`(@TempDir dir: File) {
        checkStringAdditions(dir, "\"v\" + (1 + 1)")
    }

    @Test
    fun `additions in a string template count toward the method limit`(@TempDir dir: File) {
        checkStringAdditions(dir, "\"v\${x + 1}\"")
    }

    @Test
    fun `additions inside field receivers count toward the method limit`(@TempDir dir: File) {
        checkStringAdditions(dir, "dev.mutakt.compiler.JavaFieldFixture.at(x + 1).number", prefix = "")
    }

    @Test
    fun `copies of folded expressions consume the original method budget`(@TempDir dir: File) {
        val source = buildString {
            appendLine("@Suppress(\"mutakt\") inline fun repeated(action: () -> Unit) {")
            repeat(64) { appendLine("    action()") }
            appendLine("}")
            appendLine("fun sample(x: Int): String {")
            appendLine("    repeated {")
            // Each folded expression occupies one node in every copy of the lambda.
            repeat(260) { appendLine("        \"v\" + true") }
            appendLine("    }")
            appendLine("    val values = StringBuilder()")
            repeat(501) { appendLine("    values.append(x + 1)") }
            appendLine("    return values.toString()")
            appendLine("}")
        }
        val catalog = File(dir, "mutants.tsv")
        val compiled = compile(source, catalog)
        assertEquals("2".repeat(501), compiled.call("sample", 1))
        assertEquals(0, MutantCatalog.read(catalog).count { it.operator == "ReplaceArithmetic" })
        val firstAddition = source.lines().indexOfFirst { "values.append" in it } + 1
        val limit = File(dir, SCOPE_FILE_NAME).readLines().single { it.startsWith("size_limit\t") }
        assertEquals("mutated=0;points=501;first_skipped_line=$firstAddition", limit.substringAfterLast('\t'))
    }

    private fun checkStringAdditions(dir: File, expression: String, prefix: String = "v") {
        val source = buildString {
            appendLine("fun sample(x: Int): String {")
            appendLine("    val result = StringBuilder()")
            repeat(501) { appendLine("    result.append($expression)") }
            appendLine("    return result.toString()")
            appendLine("}")
        }
        val catalog = File(dir, "mutants.tsv")
        val compiled = compile(source, catalog)
        val additions = MutantCatalog.read(catalog).filter { it.operator == "ReplaceArithmetic" }
        assertEquals(500, additions.size)
        assertEquals((3..502).toList(), additions.map { it.line })
        val limits = File(dir, SCOPE_FILE_NAME).readLines().filter { it.startsWith("size_limit\t") }
        assertEquals("mutated=500;points=501;first_skipped_line=503", limits.single().substringAfterLast('\t'))
        val original = prefix + "2"
        assertEquals(original.repeat(501), compiled.call("sample", 1))
        activeMutant = additions.last().id
        assertEquals(original.repeat(499) + prefix + "0" + original, compiled.call("sample", 1))
    }

    @Test
    fun `lifting constant alternatives does not publish dead arms or short circuited operands`(@TempDir dir: File) {
        val dollar = '$'
        val source = """
            fun deadIf() = "v${dollar}{if (false) 10 + 1 else 2}"
            fun shortCircuit() = "v${dollar}{true || 1 > 2}"
            fun foldedCondition() = "v${dollar}{if (1 > 2) 3 + 1 else 2}"
        """.trimIndent()
        val catalog = File(dir, "dead.tsv")
        val loader = compile(source, catalog)
        val mutants = MutantCatalog.read(catalog)
        assertEquals(listOf("ReplaceLogical", "NegateComparison"), mutants.map { it.operator })
        val edits = compile(
            """
                fun shortCircuit() = "v${dollar}{true && 1 > 2}"
                fun foldedCondition() = "v${dollar}{if (1 <= 2) 3 + 1 else 2}"
            """.trimIndent(),
            enabled = false,
        )
        activeMutant = mutants.first().id
        assertStringResult("shortCircuit", { edits.call("shortCircuit") }, { loader.call("shortCircuit") })
        activeMutant = mutants[1].id
        assertStringResult("foldedCondition", { edits.call("foldedCondition") }, { loader.call("foldedCondition") })
    }

    @Test
    fun `each folded source edit returns the same string reference as ordinary Kotlin`(@TempDir dir: File) {
        val dollar = '$'
        val shapes = listOf(
            "\"v${dollar}{1 + 1}\"" to listOf("\"v${dollar}{1 - 1}\""),
            "\"v${dollar}{10 + 2 + 3}\"" to listOf("\"v${dollar}{10 - 2 + 3}\"", "\"v${dollar}{10 + 2 - 3}\""),
            "\"v\" + (1 + 1)" to listOf("\"v\" + (1 - 1)"),
            "\"v${dollar}{1 < 2}\"" to listOf("\"v${dollar}{1 >= 2}\""),
            "\"v${dollar}{1 < 1}\"" to listOf("\"v${dollar}{1 >= 1}\"", "\"v${dollar}{1 <= 1}\""),
            "\"v${dollar}{1 == 2}\"" to listOf("\"v${dollar}{1 != 2}\""),
            "\"v${dollar}{!true}\"" to listOf("\"v${dollar}{true}\""),
            "\"v${dollar}{true && false}\"" to listOf("\"v${dollar}{true || false}\""),
            "\"v${dollar}{if (true) 1 + 1 else 3}\"" to listOf("\"v${dollar}{if (true) 1 - 1 else 3}\""),
            "\"v${dollar}{3 * 0}\"" to listOf("\"v${dollar}{3 / 0}\""),
            "\"${dollar}{Kind.A.name}:${dollar}{(BASE + 2) * 3}\"" to listOf(
                "\"${dollar}{Kind.A.name}:${dollar}{(BASE - 2) * 3}\"", "\"${dollar}{Kind.A.name}:${dollar}{(BASE + 2) / 3}\""),
            "\"${dollar}{1 + 2}\"" to listOf("\"${dollar}{1 - 2}\""),
        )
        val prefix = "const val BASE = 1\nenum class Kind { A }\n"
        val source = prefix + shapes.mapIndexed { i, (expr, _) -> "fun case$i() = $expr" }.joinToString("\n") +
            "\nfun dynamic(x: Int) = \"v\" + (x + 1)"
        val oracle = source + "\n" + shapes.flatMapIndexed { i, (_, edits) ->
            edits.mapIndexed { j, edit -> "fun edited${i}_$j() = $edit" }
        }.joinToString("\n")
        val regular = compile(oracle, enabled = false)
        val catalog = File(dir, "mutants.tsv")
        val mutated = compile(source, catalog, arguments = listOf("-Werror"))
        val mutants = MutantCatalog.read(catalog)
        for ((i, shape) in shapes.withIndex()) {
            val name = "case$i"
            val sameLine = mutants.filter { it.line == i + 3 }
            assertEquals(shape.second.size, sameLine.size, name)
            for (unrelated in listOf(NO_MUTANT, ":unrelated#0", mutants.last().id)) {
                activeMutant = unrelated
                assertStringResult(name, { regular.call(name) }, { mutated.call(name) })
            }
            for ((j, mutant) in sameLine.withIndex()) {
                activeMutant = mutant.id
                val edited = { regular.call("edited${i}_$j") }
                val expected = runCatching(edited)
                if (expected.isSuccess) assertStringResult(mutant.toString(), edited) { mutated.call(name) }
                else {
                    val actual = assertThrows(InvocationTargetException::class.java) { mutated.call(name) }
                    assertEquals(expected.exceptionOrNull()?.cause?.javaClass, actual.cause?.javaClass)
                }
            }
        }
        activeMutant = NO_MUTANT
        assertNotSame("v2", mutated.call("dynamic", 1))
    }

    @Test
    fun `a folded expression can use the exact copy budget`(@TempDir dir: File) {
        val body = List(128) { "${'$'}{1 + 1}" }.joinToString(",")
        val source = """
            fun atLimit() = "$body"
            fun overLimit() = "x$body"
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val compiled = compile(source, catalog)
        val mutants = MutantCatalog.read(catalog)
        // 128 three-node additions, 127 separators and the concatenation make 512 nodes.
        // Copying those for all 128 alternatives uses exactly 65,536 nodes.
        val atLimit = mutants.filter { it.line == 1 }
        assertEquals(128, atLimit.size)
        assertTrue(atLimit.all { it.operator == "ReplaceArithmetic" })
        assertTrue(mutants.none { it.line == 2 })
        assertTrue(File(dir, SCOPE_FILE_NAME).readText().contains("constant expression\tmutated=0;points=128"))
        val expected = List(128) { "2" }.joinToString(",")
        assertEquals(expected, compiled.call("atLimit"))
        assertEquals("x$expected", compiled.call("overLimit"))
        activeMutant = mutants.first().id
        assertEquals("0" + expected.drop(1), compiled.call("atLimit"))
        assertEquals("x$expected", compiled.call("overLimit"))
    }

    @Test
    fun `large folded expressions keep the original and record the omitted sites`(@TempDir dir: File) {
        val dollar = '$'
        val body = List(160) { "${dollar}{\n1 + 1}" }.joinToString("")
        val catalog = File(dir, "large.tsv")
        val compiled = compile("fun text() = \"$body\"", catalog, arguments = listOf("-Werror"))
        assertSame("2".repeat(160).intern(), compiled.call("text"))
        assertTrue(MutantCatalog.read(catalog).isEmpty())
        val scope = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }.filter { it[3] == "constant expression" }
        assertEquals("mutated=0;points=160;first_skipped_line=2", scope.single { it[0] == "size_limit" }[4])
        val ranges = scope.filter { it[0] == "skipped_range" }.map { it[2] to it[4] }
        assertEquals(listOf("2" to "reason=size_limit;end_line=161"), ranges)
    }
}
