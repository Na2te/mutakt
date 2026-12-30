package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class SourceEditParityTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    @Test
    fun `a compilable guard edit can select a different overload`(@TempDir dir: File) {
        val source = """
            @Suppress("mutakt") fun describe(n: Int) = "integer"
            @Suppress("mutakt") fun describe(n: Any?) = "other"
            fun check(n: Int?) = if (n != null) describe(n) else "absent"
        """.trimIndent()
        val edited = compile(source.replace("n != null", "n == null"), enabled = false)
        val catalog = File(dir, "mutants.tsv")
        val actual = compile(source, catalog)
        assertEquals("absent", actual.call("check", null))
        assertEquals("integer", actual.call("check", 1))
        assertEquals("other", edited.call("check", null))
        assertEquals("absent", edited.call("check", 1))
        // Flipping only the comparison would keep the Int overload and unbox null.
        assertEquals(0, MutantCatalog.read(catalog).count { it.operator == "NegateEquality" })
        val skipped = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }
            .filter { it[0] == "smart_cast_skipped" && it[3] == "NegateEquality" }
        assertEquals(listOf("3"), skipped.map { it[2] })
    }

    @Test
    fun `an inline call after suspension preserves exceptions and side effects`(@TempDir dir: File) {
        val source = """
            import kotlin.coroutines.*
            private val trace = StringBuilder()
            private lateinit var saved: Continuation<Int>
            @Suppress("mutakt")
            private suspend fun pause(): Int = suspendCoroutine { saved = it }
            private inline fun divide(value: Int, next: () -> Int) = value / next()
            @Suppress("mutakt")
            fun run(divisor: Int): String {
                trace.clear()
                val block: suspend () -> Int = {
                    val value = pause()
                    trace.append("resumed,")
                    divide(value) { trace.append("argument,"); divisor }
                }
                block.startCoroutine(object : Continuation<Int> {
                    override val context = EmptyCoroutineContext
                    override fun resumeWith(result: Result<Int>) {
                        trace.append(result.fold({ it.toString() }, { it.javaClass.simpleName }))
                    }
                })
                trace.append("paused,")
                saved.resume(9)
                return trace.toString()
            }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val actual = compile(source, catalog)
        assertEquals("paused,resumed,argument,ArithmeticException", actual.call("run", 0))
        val mutant = MutantCatalog.read(catalog).single { it.operator == "ReplaceArithmetic" }
        val edited = compile(source.replace("value / next()", "value * next()"), enabled = false)
        activeMutant = mutant.id
        for (divisor in listOf(0, -2, 3)) {
            assertEquals(edited.call("run", divisor), actual.call("run", divisor), "divisor=$divisor")
        }
        activeMutant = NO_MUTANT
        assertEquals("paused,resumed,argument,3", actual.call("run", 3))
    }

    private data class Edit(val operator: String, val before: String, val after: String)

    @Test
    fun `a logical edit keeps the two original operands even when precedence changes`(@TempDir dir: File) {
        val source = """
            val trace = StringBuilder()
            @Suppress("mutakt")
            fun read(label: String, value: Boolean): Boolean { trace.append(label); return value }
            fun check(a: Boolean, b: Boolean, c: Boolean): String {
                trace.clear()
                val result = read("a", a) && read("b", b) && read("c", c)
                return trace.toString() + result
            }
        """.trimIndent()
        val left = """read("a", a) && read("b", b)"""
        val edited = compile(source.replace(left, """(read("a", a) || read("b", b))"""), enabled = false)
        val catalog = File(dir, "mutants.tsv")
        val instrumented = compile(source, catalog)
        val operators = MutantCatalog.read(catalog).filter { it.operator == "ReplaceLogical" }.sortedBy { it.column }
        assertEquals(2, operators.size)
        activeMutant = operators.first().id
        // Replacing the token without parentheses would skip c and return true.
        assertEquals("acfalse", instrumented.call("check", true, true, false))
        val booleans = listOf(false, true)
        for (a in booleans) for (b in booleans) for (c in booleans) {
            assertEquals(edited.call("check", a, b, c), instrumented.call("check", a, b, c), "a=$a b=$b c=$c")
        }
    }

    @Test
    fun `every operator matches a plain source edit and leaves the other operations alone`(@TempDir dir: File) {
        val source = """
            fun adult(age: Int): Boolean = age >= 18
            fun equal(a: Int, b: Int): Boolean = a == b
            fun sum(a: Int, b: Int): Int = a + b
            fun invert(a: Boolean): Boolean = !a
            fun both(a: Boolean, b: Boolean): Boolean = a && b
            fun optional(value: String?): String? = value
            fun write(cell: java.util.concurrent.atomic.AtomicInteger) { cell.set(7) }

            @Suppress("mutakt")
            fun observe(): List<Any?> {
                val cell = java.util.concurrent.atomic.AtomicInteger(4)
                write(cell)
                return listOf(adult(17), adult(18), adult(30), equal(1, 1), equal(1, 2),
                    sum(4, 3), sum(-1, 2), invert(true), invert(false),
                    both(true, false), both(false, true), both(true, true), both(false, false),
                    optional("text"), optional(null), cell.get())
            }
        """.trimIndent()
        val edits = listOf(
            Edit("NegateComparison", "age >= 18", "age < 18"),
            Edit("ConditionalBoundary", "age >= 18", "age > 18"),
            Edit("NegateEquality", "a == b", "a != b"),
            Edit("ReplaceArithmetic", "a + b", "a - b"),
            Edit("ZeroReturn", "a + b", "0"),
            Edit("RemoveBooleanNegation", "!a", "a"),
            Edit("ReplaceLogical", "a && b", "a || b"),
            Edit("NullReturn", "= value", "= null"),
            Edit("RemoveUnitCall", "cell.set(7)", ""),
        ) + listOf("age >= 18", "a == b", "!a", "a && b").flatMap {
            listOf(Edit("TrueReturn", it, "true"), Edit("FalseReturn", it, "false"))
        }

        // Compile all independent references together so this needs only two compiler invocations.
        val reference = compile(buildString {
            appendLine(source)
            edits.forEachIndexed { index, edit ->
                appendLine("object Case$index {")
                appendLine(source.replaceFirst(edit.before, edit.after))
                appendLine("}")
                appendLine("fun observe$index() = Case$index.observe()")
            }
        }, enabled = false)
        val catalog = File(dir, "mutants.tsv")
        val declarations = """
            data class Item(val name: String, val id: Int)
            enum class Flag { ON, OFF }
        """.trimIndent()
        val actual = compile("$source\n$declarations", catalog)
        val mutants = MutantCatalog.read(catalog)
        val original = reference.call("observe")
        assertEquals(original, actual.call("observe"))
        // Generated members must not add candidates. Match by source and operator, independent of numbering.
        assertEquals(edits.size, mutants.size)
        edits.forEachIndexed { index, edit ->
            val line = source.lines().indexOfFirst { edit.before in it } + 1
            val mutant = mutants.single { it.line == line && it.operator == edit.operator }
            val expected = reference.call("observe$index")
            assertNotEquals(original, expected, edit.toString())
            activeMutant = mutant.id
            assertEquals(expected, actual.call("observe"), mutant.toString())
        }
        activeMutant = NO_MUTANT
        assertEquals(original, actual.call("observe"))
    }
}
