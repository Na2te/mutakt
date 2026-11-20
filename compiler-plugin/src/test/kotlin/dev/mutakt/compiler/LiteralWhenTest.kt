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
    fun `a single large comma group keeps its shared body and honors the method budget`(@TempDir dir: File) {
        val catalog = File(dir, "large.tsv")
        val source = """
            fun pick(x: Int) = when (x) {
                ${(0 until 600).joinToString(", ")} -> "group"
                700 -> "next"
                else -> "other"
            }
        """.trimIndent()
        val loader = compile(source, catalog)
        val ids = MutantCatalog.read(catalog)
        assertEquals(List(500) { "NegateEquality" }, ids.map { it.operator })
        val inputs = listOf(0, 499, 599, 700, -1)
        fun values() = inputs.map { loader.call("pick", it) }
        assertEquals(listOf("group", "group", "group", "next", "other"), values())
        activeMutant = ids.first().id
        assertEquals(listOf("other", "group", "group", "group", "group"), values())
        activeMutant = ids.last().id
        assertEquals(listOf("group", "other", "group", "group", "group"), values())
    }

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

    /** `when ($subject)`의 분기 하나: 쉼표로 묶은 [keys]와 본문이 남기는 [label]. */
    private class Shape(
        val name: String,
        val param: String,
        val subject: String,
        val groups: List<Pair<List<String>, String>>,
        /** 소스의 else 분기. null이면 else가 없는 완전한 `when`이라 합성된 NoWhenBranchMatchedException으로 감. */
        val fallback: String? = "hit(\"D\")",
    ) {
        val keyCount get() = groups.sumOf { it.first.size }

        fun source() = "fun $name($param): String = when ($subject) { " +
            groups.joinToString("; ") { (keys, label) -> "${keys.joinToString(", ")} -> hit(\"$label\")" } +
            (fallback?.let { "; else -> $it" } ?: "") + " }"

        /** [flipped]번째 키(소스 순서) 하나만 `!=`로 바꾼 직접 편집본. 대상은 한 번만 평가함. */
        fun oracle(flipped: Int): String {
            var flat = 0
            val branches = groups.joinToString("; ") { (keys, label) ->
                keys.joinToString(" || ") { if (flat++ == flipped) "s != $it" else "s == $it" } + " -> hit(\"$label\")"
            }
            return "fun ${name}Flip$flipped($param): String { val s = $subject; " +
                "return when { $branches; else -> ${fallback ?: "throw NoWhenBranchMatchedException()"} } }"
        }
    }

    private val common = """
        enum class Shade { RED, BLUE, GREEN, GOLD }
        enum class E { A, B }
        enum class Two { X, Y }
        const val BASE = 10
        val trace = StringBuilder()
        @Suppress("mutakt") fun resetTrace() { trace.clear() }
        @Suppress("mutakt") fun getTraceText() = trace.toString()
        @Suppress("mutakt") fun key(n: Int): Int { trace.append("S"); return n }
        @Suppress("mutakt") fun shade(n: Int): Shade { trace.append("S"); return Shade.entries[n] }
        @Suppress("mutakt") fun hit(label: String): String { trace.append(label); return label }
    """.trimIndent()

    private fun observe(loader: ClassLoader, name: String, vararg args: Any?): Pair<Any?, Any?> {
        loader.call("resetTrace")
        val result = try { loader.call(name, *args) } catch (ex: InvocationTargetException) { ex.targetException.javaClass.name }
        return result to loader.call("getTraceText")
    }

    @Test
    fun `grouped, computed and nullable keys each match a one-key Kotlin edit and share one body`(@TempDir dir: File) {
        val shapes = listOf(
            Shape("group", "n: Int", "key(n)", listOf(listOf("1", "2") to "G", listOf("3") to "T")),
            Shape("tint", "n: Int", "shade(n)", listOf(listOf("Shade.RED", "Shade.BLUE") to "G", listOf("Shade.GREEN") to "T")),
            Shape("computed", "x: Int", "x", listOf(listOf("BASE + 1") to "a", listOf("BASE + 2", "BASE + 3") to "b")),
            Shape("chars", "c: Char", "c", listOf(listOf("'a'", "'b'") to "ab", listOf("'z'") to "z")),
            Shape("nullable", "e: E?", "e", listOf(listOf("E.A") to "A", listOf("null") to "N")),
            Shape("nullableGroup", "e: E?", "e", listOf(listOf("E.A", "null") to "AN")),
            Shape("total", "t: Two", "t", listOf(listOf("Two.X", "Two.Y") to "any"), fallback = null),
        )
        fun inputs(shape: Shape, loader: ClassLoader): List<Any?> = when (shape.name) {
            "group", "tint" -> listOf(0, 1, 2, 3)
            "computed" -> listOf(0, 11, 12, 13, 14)
            "chars" -> listOf('a', 'b', 'c', 'z')
            "nullable", "nullableGroup" -> listOf<Any?>(null) + loader.loadClass("E").enumConstants
            else -> loader.loadClass("Two").enumConstants.toList()
        }
        val source = common + "\n" + shapes.joinToString("\n") { it.source() }
        val oracle = source + "\n" + shapes.flatMap { shape -> (0 until shape.keyCount).map { shape.oracle(it) } }.joinToString("\n")
        val regular = compile(oracle, enabled = false)
        val catalog = File(dir, "mutants.tsv")
        val instrumented = compile(source, catalog)
        val mutants = MutantCatalog.read(catalog)
        val lines = source.lines()

        val bytecode = ClassNode(Opcodes.ASM9)
        instrumented.getResourceAsStream("SourceKt.class")!!.use { ClassReader(it.readBytes()).accept(bytecode, 0) }
        for (shape in shapes) {
            val line = lines.indexOfFirst { it.startsWith("fun ${shape.name}(") } + 1
            // 쉼표로 묶인 키도 키마다 하나씩 받고, 합성된 `||`는 받지 않음. 열은 소스에서 키가 있는 자리임.
            val sites = mutants.filter { it.line == line }
            assertEquals(List(shape.keyCount) { "NegateEquality" }, sites.map { it.operator }, shape.name)
            val keyText = shape.groups.flatMap { it.first }
            var from = lines[line - 1].indexOf("when (")
            assertEquals(keyText.map { key -> lines[line - 1].indexOf(key, from).also { from = it + key.length } + 1 }, sites.map { it.column }, shape.name)
            if (shape.name == "group") {
                val method = bytecode.methods.single { it.name == shape.name }
                assertTrue(method.instructions.any { it.opcode == Opcodes.TABLESWITCH || it.opcode == Opcodes.LOOKUPSWITCH }, shape.name)
            }

            for (id in listOf(NO_MUTANT, ":other#1")) {
                activeMutant = id
                for ((plain, mutated) in inputs(shape, regular) zip inputs(shape, instrumented)) {
                    assertEquals(observe(regular, shape.name, plain), observe(instrumented, shape.name, mutated), "${shape.name} $id $mutated")
                }
            }
            for ((flipped, site) in sites.withIndex()) {
                activeMutant = site.id
                for ((plain, mutated) in inputs(shape, regular) zip inputs(shape, instrumented)) {
                    assertEquals(
                        observe(regular, "${shape.name}Flip$flipped", plain), observe(instrumented, shape.name, mutated),
                        "${shape.name} key $flipped input $mutated",
                    )
                }
            }
        }

        // The plan's truth table for `1, 2 -> G; 3 -> T; else -> D`. The subject runs once and the shared body once.
        val group = mutants.filter { it.line == lines.indexOfFirst { it.startsWith("fun group(") } + 1 }
        fun table() = (0..3).map { instrumented.call("group", it) }
        activeMutant = NO_MUTANT
        assertEquals(listOf("D", "G", "G", "T"), table())
        assertEquals("SG", observe(instrumented, "group", 2).second)
        activeMutant = group[0].id
        assertEquals(listOf("G", "D", "G", "G"), table())
        activeMutant = group[1].id
        assertEquals(listOf("G", "G", "D", "G"), table())
        activeMutant = group[2].id
        assertEquals(listOf("T", "G", "G", "D"), table())
    }

    @Test
    fun `grouped keys keep break, continue and return and a missing default behaves like Kotlin`(@TempDir dir: File) {
        fun loop(name: String, one: String, two: String, three: String) = """
            fun $name(xs: IntArray): String {
                val out = StringBuilder()
                outer@ for (n in xs) {
                    when {
                        $one -> continue@outer
                        $two -> break@outer
                        $three -> return out.append("ret").toString()
                        else -> out.append(n)
                    }
                    out.append("|")
                }
                return out.toString()
            }
        """.trimIndent()
        // Keys 1, 2 -> continue; 3 -> break; 4 -> return. The oracle flips the nth key of the same `when`.
        val grouped = """
            fun loop(xs: IntArray): String {
                val out = StringBuilder()
                outer@ for (n in xs) {
                    when (n) {
                        1, 2 -> continue@outer
                        3 -> break@outer
                        4 -> return out.append("ret").toString()
                        else -> out.append(n)
                    }
                    out.append("|")
                }
                return out.toString()
            }
            fun statement(x: Int): String {
                var out = "none"
                when (x) { 1, 2 -> out = "g"; 3 -> out = "t" }
                return out
            }
        """.trimIndent()
        val conditions = listOf("n == 1", "n == 2", "n == 3", "n == 4")
        val oracles = (0..3).joinToString("\n") { flipped ->
            val c = conditions.mapIndexed { i, text -> if (i == flipped) text.replace("==", "!=") else text }
            loop("loopFlip$flipped", "${c[0]} || ${c[1]}", c[2], c[3])
        }
        val regular = compile(grouped + "\n" + oracles, enabled = false)
        val catalog = File(dir, "mutants.tsv")
        val instrumented = compile(grouped, catalog)
        val mutants = MutantCatalog.read(catalog)
        val loop = mutants.filter { it.line in 1..14 }
        val statement = mutants.filter { it.line > 14 }
        assertEquals(List(4) { "NegateEquality" }, loop.map { it.operator })
        assertEquals(List(3) { "NegateEquality" }, statement.map { it.operator })

        val inputs = listOf(intArrayOf(0, 1, 2, 5, 3, 9), intArrayOf(0, 4, 1), intArrayOf(2, 1), intArrayOf())
        for (id in listOf(NO_MUTANT, ":other#1")) {
            activeMutant = id
            for (xs in inputs) assertEquals(regular.call("loop", xs), instrumented.call("loop", xs), "$id ${xs.toList()}")
        }
        assertEquals("0|5|", instrumented.call("loop", inputs[0]))
        assertEquals("0|ret", instrumented.call("loop", inputs[1]))
        for ((flipped, site) in loop.withIndex()) {
            activeMutant = site.id
            for (xs in inputs) {
                assertEquals(regular.call("loopFlip$flipped", xs), instrumented.call("loop", xs), "key $flipped ${xs.toList()}")
            }
        }

        // A statement `when` without `else` just moves on when no key matches, also after a flipped key.
        activeMutant = NO_MUTANT
        assertEquals(listOf("none", "g", "g", "t", "none"), (0..4).map { instrumented.call("statement", it) })
        activeMutant = statement[0].id
        assertEquals(listOf("g", "none", "g", "g", "g"), (0..4).map { instrumented.call("statement", it) })
        activeMutant = statement[2].id
        assertEquals(listOf("t", "g", "g", "none", "t"), (0..4).map { instrumented.call("statement", it) })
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
