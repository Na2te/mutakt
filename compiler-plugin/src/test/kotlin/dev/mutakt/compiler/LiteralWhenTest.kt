package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.Opcodes
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.InvocationTargetException

class LiteralWhenTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    @Test
    fun `Java enums and repeated integer keys keep their ordinary dispatch`(@TempDir dir: File) {
        val catalog = File(dir, "skipped.tsv")
        val compiled = compile("""
            import java.time.DayOfWeek
            fun day(key: DayOfWeek) = when (key) { DayOfWeek.MONDAY -> "M"; DayOfWeek.FRIDAY -> "F"; else -> "other" }
            fun duplicate(key: Int) = when (key) { 1 -> "first"; 1 -> "second"; 2 -> "two"; else -> "other" }
        """.trimIndent(), catalog)
        assertTrue(MutantCatalog.read(catalog).isEmpty())
        assertEquals("F", compiled.call("day", java.time.DayOfWeek.FRIDAY))
        assertEquals("first", compiled.call("duplicate", 1))
    }

    @Test
    fun `case comparisons match individual Kotlin edits and run the subject and body once`(@TempDir dir: File) {
        val common = """
            enum class Shade { RED, BLUE, GREEN }
            val trace = StringBuilder()
            @Suppress("mutakt") fun resetTrace() { trace.clear() }
            @Suppress("mutakt") fun getTraceText() = trace.toString()
            @Suppress("mutakt") fun key(n: Int): Int { trace.append("S"); return n }
            @Suppress("mutakt") fun shade(n: Int): Shade { trace.append("S"); return Shade.entries[n] }
            @Suppress("mutakt") fun hit(label: String, value: Any): String { trace.append(label); return label + value }
        """.trimIndent()
        val intKeys = listOf("10", "20", "50")
        val enumKeys = listOf("Shade.RED", "Shade.BLUE", "Shade.GREEN")
        fun definition(name: String, keys: List<String>, subject: String, flipped: Int? = null): String {
            val header = if (flipped == null) "when (val s = $subject)" else "val s = $subject; return when"
            val start = if (flipped == null) "fun $name(n: Int): String = " else "fun $name(n: Int): String { "
            val branches = keys.mapIndexed { i, k ->
                val condition = if (flipped == null) k else if (i == flipped) "s != $k" else "s == $k"
                "    $condition -> hit(\"$i\", s)"
            }.toMutableList()
            if (keys == intKeys) branches += "    else -> hit(\"D\", s)"
            else if (flipped != null) branches += "    else -> throw NoWhenBranchMatchedException()"
            return "$start$header {\n" + branches.joinToString("\n") + if (flipped == null) "\n}" else "\n} }"
        }
        val tables = listOf(Triple("table", intKeys, "key(n)"), Triple("palette", enumKeys, "shade(n)"))
        val source = common + "\n" + tables.joinToString("\n") { (name, keys, subject) -> definition(name, keys, subject) }
        val oracle = source + "\n" + tables.flatMap { (name, keys, subject) ->
            keys.indices.map { definition("$name$it", keys, subject, it) }
        }.joinToString("\n")
        val regular = compile(oracle, enabled = false)
        val catalog = File(dir, "mutants.tsv")
        val instrumented = compile(source, catalog)
        val mutants = MutantCatalog.read(catalog)
        assertEquals(List(6) { "NegateEquality" }, mutants.map { it.operator })

        fun observe(loader: ClassLoader, name: String, input: Int): Pair<Any?, Any?> {
            loader.call("resetTrace")
            val result = try { loader.call(name, input) } catch (ex: InvocationTargetException) { ex.targetException.javaClass.name }
            return result to loader.call("getTraceText")
        }
        val bytecode = ClassNode(Opcodes.ASM9)
        instrumented.getResourceAsStream("SourceKt.class")!!.use { ClassReader(it.readBytes()).accept(bytecode, 0) }
        for ((name, keys, _) in tables) {
            val method = bytecode.methods.single { it.name == name }
            assertTrue(method.instructions.any { it.opcode == Opcodes.TABLESWITCH || it.opcode == Opcodes.LOOKUPSWITCH }, name)
            val inputs = if (keys == intKeys) listOf(-1, 10, 15, 20, 50, 51) else listOf(0, 1, 2)
            for (id in listOf(NO_MUTANT, ":other#1")) {
                activeMutant = id
                for (input in inputs) assertEquals(observe(regular, name, input), observe(instrumented, name, input), name)
            }
            for ((i, key) in keys.withIndex()) {
                val line = source.lines().indexOfFirst { it.trimStart().startsWith("$key ->") } + 1
                val mutant = mutants.single { it.line == line }
                assertEquals(source.lines()[line - 1].indexOf(key) + 1, mutant.column)
                activeMutant = mutant.id
                for (input in inputs) {
                    assertEquals(observe(regular, "$name$i", input), observe(instrumented, name, input), "$name $key $input")
                }
            }
        }
    }

    @Test
    fun `statement case fallthrough and null enum subjects keep Kotlin behavior`(@TempDir dir: File) {
        val source = """
            enum class E { A, B, C }
            @Suppress("UNCHECKED_CAST", "mutakt") fun <T> missing(): T = null as T
            fun enumNull(): String = when (missing<E>()) { E.A -> "a"; E.B -> "b"; else -> "x" }
            fun statement(x: Int): String {
                var out = "none"
                when (x) { 4 -> out = "four"; 6 -> out = "six" }
                return out
            }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val mutants = MutantCatalog.read(catalog)
        assertEquals(4, mutants.size)
        for (id in listOf(NO_MUTANT) + mutants.map { it.id }) {
            activeMutant = id
            val error = runCatching { loader.call("enumNull") }.exceptionOrNull() as InvocationTargetException
            assertTrue(error.targetException is NullPointerException)
        }
        activeMutant = mutants.filter { it.line == 6 }.first().id
        assertEquals("four", loader.call("statement", 0))
        assertEquals("none", loader.call("statement", 4))
    }
}
