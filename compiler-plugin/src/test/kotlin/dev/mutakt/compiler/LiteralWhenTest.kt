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
    @Test
    fun `a computed key runs once and each when comparison can be flipped separately`(@TempDir dir: File) {
        val source = """
            var calls = 0
            @Suppress("mutakt") fun key(): Int { calls++; return 7 }
            fun pick(x: Int): String = when (x) {
                key() -> "computed"
                2 -> "two"
                else -> "other"
            }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val comparisons = MutantCatalog.read(catalog).filter { it.operator == "NegateEquality" }.sortedBy { it.line }
        assertEquals(listOf(4, 5), comparisons.map { it.line })
        fun results() = listOf(7, 2, 9).map { loader.call("pick", it) }
        assertEquals(listOf("computed", "two", "other"), results())
        activeMutant = comparisons[0].id
        assertEquals(listOf("other", "computed", "computed"), results())
        activeMutant = comparisons[1].id
        assertEquals(listOf("computed", "other", "two"), results())
        assertEquals(9, loader.loadClass("SourceKt").getMethod("getCalls").invoke(null))
    }

    @Test
    fun `written joins with repeated keys fit into one JVM method`(@TempDir dir: File) {
        val keys = List(120) { "key$it" }
        val conditions = keys.map { "s == \"$it\"" }
        val source = buildString {
            appendLine("fun choose(s: String): String = when {")
            appendLine(conditions.joinToString(" || ") + " -> \"group\"")
            conditions.forEachIndexed { i, condition -> appendLine("$condition -> \"repeat$i\"") }
            appendLine("else -> \"miss\" }")
        }
        val catalog = File(dir, "mutants.tsv")
        val compiled = compile(source, catalog)
        val mutants = MutantCatalog.read(catalog)
        val joins = mutants.filter { it.operator == "ReplaceLogical" }
        assertEquals(keys.size - 1, joins.size)
        assertEquals(keys.size * 2, mutants.count { it.operator == "NegateEquality" })
        for (i in listOf(0, 55, 119)) assertEquals("group", compiled.call("choose", keys[i]))
        activeMutant = joins.last().id
        for (i in listOf(0, 55, 119)) assertEquals("repeat$i", compiled.call("choose", keys[i]))
        assertEquals("miss", compiled.call("choose", "another key"))
    }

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
    fun `Java enum keys and repeated integer keys are mutated one key at a time and fall through to the repeat`(@TempDir dir: File) {
        val source = """
            import java.time.DayOfWeek
            fun day(key: DayOfWeek) = when (key) { DayOfWeek.MONDAY -> "M"; DayOfWeek.FRIDAY -> "F"; else -> "other" }
            fun duplicate(key: Int) = when (key) { 1 -> "first"; 1 -> "second"; 2 -> "two"; else -> "other" }
            fun guardedDay(key: DayOfWeek, flag: Boolean) = when (key) { DayOfWeek.MONDAY if flag -> "guard"; DayOfWeek.MONDAY -> "M"; DayOfWeek.FRIDAY -> "F"; else -> "other" }
        """.trimIndent()
        // 한 키만 `!=`로 바꾼 직접 편집본. 중복 키는 앞 키가 빠지면 뒤의 같은 키 분기가 이어받음.
        fun flips(name: String, type: String, keys: List<String>, labels: List<String>) = keys.indices.joinToString("\n") { flipped ->
            val branches = keys.mapIndexed { i, key -> "s ${if (i == flipped) "!=" else "=="} $key -> \"${labels[i]}\"" }
            "fun ${name}Flip$flipped(key: $type) = run { val s = key; when { ${branches.joinToString("; ")}; else -> \"other\" } }"
        }
        val guarded = (0..2).joinToString("\n") { flipped ->
            val op = List(3) { if (it == flipped) "!=" else "==" }
            "fun guardFlip$flipped(s: DayOfWeek, flag: Boolean) = when { s ${op[0]} DayOfWeek.MONDAY && flag -> \"guard\"; " +
                "s ${op[1]} DayOfWeek.MONDAY -> \"M\"; s ${op[2]} DayOfWeek.FRIDAY -> \"F\"; else -> \"other\" }"
        }
        val oracle = listOf(source, flips("day", "DayOfWeek", listOf("DayOfWeek.MONDAY", "DayOfWeek.FRIDAY"), listOf("M", "F")),
            flips("duplicate", "Int", listOf("1", "1", "2"), listOf("first", "second", "two")), guarded).joinToString("\n")
        val regular = compile(oracle, enabled = false)
        val catalog = File(dir, "mutants.tsv")
        val compiled = compile(source, catalog)
        val mutants = MutantCatalog.read(catalog)
        fun sites(name: String) =
            mutants.filter { it.line == source.lines().indexOfFirst { l -> l.startsWith("fun $name(") } + 1 }.sortedBy { it.column }
        assertEquals(List(2) { "NegateEquality" }, sites("day").map { it.operator })
        assertEquals(List(3) { "NegateEquality" }, sites("duplicate").map { it.operator })
        assertEquals(List(3) { "NegateEquality" }, sites("guardedDay").map { it.operator })

        assertEquals("F", compiled.call("day", java.time.DayOfWeek.FRIDAY))
        assertEquals("first", compiled.call("duplicate", 1))
        for ((flipped, site) in sites("guardedDay").withIndex()) {
            activeMutant = site.id
            for (key in java.time.DayOfWeek.values()) for (flag in listOf(false, true)) {
                assertEquals(regular.call("guardFlip$flipped", key, flag), compiled.call("guardedDay", key, flag))
            }
        }
        for ((flipped, site) in sites("day").withIndex()) {
            activeMutant = site.id
            for (key in java.time.DayOfWeek.values()) {
                assertEquals(regular.call("dayFlip$flipped", key), compiled.call("day", key), "day $flipped $key")
            }
        }
        for ((flipped, site) in sites("duplicate").withIndex()) {
            activeMutant = site.id
            for (key in 0..3) {
                assertEquals(regular.call("duplicateFlip$flipped", key), compiled.call("duplicate", key), "duplicate $flipped $key")
            }
            // 첫 `1`을 뒤집으면 값 1은 뒤의 `1` 분기로 가고, 뒤의 `1`을 뒤집으면 앞의 분기가 그대로 받음.
            if (flipped == 0) assertEquals("second", compiled.call("duplicate", 1))
            if (flipped == 1) assertEquals("first", compiled.call("duplicate", 1))
        }
    }

    @Test
    fun `a written or on repeated String keys that lowers to a switch keeps the switch and matches one-operator edits`(@TempDir dir: File) {
        // 소스에 쓴 `||`로 이은 String 비교도 백엔드가 switch로 내림. 해시는 셋 이상이고 `"Aa"`와 `"BB"`는 충돌함.
        // 분기: OR 앞의 다른 분기, 한쪽만 맞을 수 있는 OR, 같은 값이 양쪽인 OR, 뒤의 같은 키.
        val groups = listOf(listOf("\"c\""), listOf("\"Aa\"", "\"BB\""), listOf("\"d\"", "\"d\""), listOf("\"Aa\""))
        val labels = listOf("early", "or", "same", "late")
        fun function(name: String, flippedKey: Int? = null, andBranch: Int? = null): String {
            var flat = 0
            val branches = groups.mapIndexed { i, keys ->
                val joiner = if (i == andBranch) " && " else " || "
                keys.joinToString(joiner) { key -> "s ${if (flat++ == flippedKey) "!=" else "=="} $key" } + " -> \"${labels[i]}\""
            }
            return "fun $name(s: String): String = when {\n" + branches.joinToString("\n") { "    $it" } + "\n    else -> \"other\"\n}"
        }
        val source = function("choose")
        val orBranches = groups.indices.filter { groups[it].size > 1 }
        val oracle = listOf(source) + (0 until 6).map { function("chooseKey$it", flippedKey = it) } +
            orBranches.mapIndexed { n, branch -> function("chooseAnd$n", andBranch = branch) }
        val regular = compile(oracle.joinToString("\n"), enabled = false)
        val catalog = File(dir, "mutants.tsv")
        val compiled = compile(source, catalog)
        val mutants = MutantCatalog.read(catalog)
        val comparisons = mutants.filter { it.operator == "NegateEquality" }.sortedWith(compareBy({ it.line }, { it.column }))
        val logical = mutants.filter { it.operator == "ReplaceLogical" }.sortedBy { it.line }
        // 키마다 비교 ID 하나, 직접 쓴 `||`마다 ReplaceLogical 하나.
        assertEquals(6, comparisons.size)
        assertEquals(2, logical.size)

        for (loader in listOf(regular, compiled)) {
            val bytecode = ClassNode(Opcodes.ASM9)
            loader.getResourceAsStream("SourceKt.class")!!.use { ClassReader(it.readBytes()).accept(bytecode, 0) }
            assertTrue(bytecode.methods.single { it.name == "choose" }.instructions.any {
                it.opcode == Opcodes.TABLESWITCH || it.opcode == Opcodes.LOOKUPSWITCH
            })
        }
        val inputs = listOf("Aa", "BB", "c", "d", "x")
        fun values(loader: ClassLoader, name: String) = inputs.map { loader.call(name, it) }
        for (id in listOf(NO_MUTANT, ":other#1")) {
            activeMutant = id
            assertEquals(values(regular, "choose"), values(compiled, "choose"), id)
        }
        assertEquals(listOf("or", "or", "early", "same", "other"), values(regular, "choose"))
        for ((flipped, site) in comparisons.withIndex()) {
            activeMutant = site.id
            assertEquals(values(regular, "chooseKey$flipped"), values(compiled, "choose"), "key $flipped")
        }
        for ((n, site) in logical.withIndex()) {
            activeMutant = site.id
            assertEquals(values(regular, "chooseAnd$n"), values(compiled, "choose"), "or $n")
        }
        // `"Aa" || "BB"`를 `&&`로 바꾸면 한쪽만 맞는 값이 뒤의 같은 키 `"Aa"` 분기로 넘어가고, 같은 값이 양쪽인 `"d" || "d"`는 그대로임.
        activeMutant = logical[0].id
        assertEquals(listOf("late", "other", "early", "same", "other"), values(compiled, "choose"))
        activeMutant = logical[1].id
        assertEquals(listOf("or", "or", "early", "same", "other"), values(compiled, "choose"))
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
    fun `if and else-if chains keep the backend switch and its null check`(@TempDir dir: File) {
        // `if`도 `when`처럼 switch가 됨. 널이 든 대상은 평소 빌드에서 `hashCode()`·unboxing으로 NPE를 냄.
        fun shapes(flip: Int? = null, and: Int? = null): String {
            var key = 0
            fun eq(subject: String, value: String) = "$subject ${if (key++ == flip) "!=" else "=="} $value"
            val single = listOf("\"GET\"", "\"HEAD\"", "\"OPTIONS\"").map { eq("m", it) }
            val condition = when (and) {
                0 -> "${single[0]} && ${single[1]} || ${single[2]}"
                1 -> "(${single[0]} || ${single[1]}) && ${single[2]}"
                else -> single.joinToString(" || ")
            }
            return """
                var hit = ""
                private fun single(m: String) = if ($condition) 1 else 0
                private fun noElse(s: String) { if (${eq("s", "\"a\"")}) hit = "A" else if (${eq("s", "\"b\"")}) hit = "B" else if (${eq("s", "\"c\"")}) hit = "C" }
                private fun chainInt(x: Int) = if (${eq("x", "1")}) "a" else if (${eq("x", "2")}) "b" else if (${eq("x", "3")}) "c" else "d"
                private fun chainChar(c: Char) = if (${eq("c", "'x'")}) 1 else if (${eq("c", "'y'")}) 2 else 0
                fun callSingle(xs: List<String>) = single(xs[0])
                fun callNoElse(xs: List<String>): String { hit = ""; noElse(xs[0]); return hit }
                fun callInt(xs: List<Int>) = chainInt(xs[0])
                fun callChar(xs: List<Char>) = chainChar(xs[0])
            """.trimIndent()
        }
        val inputs = mapOf(
            "callSingle" to listOf("GET", "HEAD", "OPTIONS", "PUT"), "callNoElse" to listOf("a", "b", "c", "z"),
            "callInt" to listOf(0, 1, 2, 3), "callChar" to listOf('x', 'y', 'q'),
        )
        fun observe(loader: ClassLoader, name: String, input: Any?) =
            runCatching { loader.call(name, listOf(input)) }.fold({ it }, { (it as InvocationTargetException).targetException.javaClass })
        fun values(loader: ClassLoader, nulls: Boolean = true) = inputs.mapValues { (name, keys) ->
            (keys + if (nulls) listOf(null) else emptyList()).map { observe(loader, name, it) }
        }
        val regular = compile(shapes(), enabled = false)
        val catalog = File(dir, "mutants.tsv")
        val compiled = compile(shapes(), catalog)
        for (loader in listOf(regular, compiled)) {
            val bytecode = ClassNode(Opcodes.ASM9)
            loader.getResourceAsStream("SourceKt.class")!!.use { ClassReader(it.readBytes()).accept(bytecode, 0) }
            for (name in listOf("single", "noElse", "chainInt", "chainChar")) {
                assertTrue(bytecode.methods.single { it.name == name }.instructions.any {
                    it.opcode == Opcodes.TABLESWITCH || it.opcode == Opcodes.LOOKUPSWITCH
                }, name)
            }
        }
        val plain = values(regular)
        assertEquals(List(4) { NullPointerException::class.java }, plain.values.map { it.last() })
        for (id in listOf(NO_MUTANT, ":other#0", "#99999")) {
            activeMutant = id
            assertEquals(plain, values(compiled), id)
        }
        val mutants = MutantCatalog.read(catalog)
        val comparisons = mutants.filter { it.operator == "NegateEquality" }.sortedWith(compareBy({ it.line }, { it.column }))
        val logical = mutants.filter { it.operator == "ReplaceLogical" }.sortedBy { it.column }
        assertEquals(11, comparisons.size)
        assertEquals(2, logical.size)
        for ((flip, site) in comparisons.withIndex()) {
            activeMutant = site.id
            assertEquals(values(compile(shapes(flip = flip), enabled = false), nulls = false), values(compiled, nulls = false), "key $flip")
        }
        for ((and, site) in logical.withIndex()) {
            activeMutant = site.id
            assertEquals(values(compile(shapes(and = and), enabled = false), nulls = false), values(compiled, nulls = false), "or $and")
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

    @Test
    fun anUnreachableSwitchDoesNotHideTheLiveSwitchAfterIt(@TempDir dir: File) {
        val source = """
            fun classify(x: Int, key: Int): String {
                if (x > 0 && x <= 0) {
                    return when {
                        key == 1 || key == 2 -> "dead"
                        key == 3 -> "unused"
                        else -> "impossible"
                    }
                }
                return when (key) {
                    1, 2 -> "low"
                    3 -> "high"
                    else -> "other"
                }
            }
        """.trimIndent()
        val catalog = File(dir, "unreachable.tsv")
        val loader = compile(source, catalog)
        val sites = MutantCatalog.read(catalog)
        assertTrue(sites.none { it.line in 3..7 }, sites.toString())
        val comparisons = sites.filter { it.operator == "NegateEquality" }
        assertEquals(listOf(10, 10, 11), comparisons.map { it.line })
        for (x in -1..1) for (key in 0..4) {
            activeMutant = NO_MUTANT
            fun label(n: Int?) = when (n) { 1, 2 -> "low"; 3 -> "high"; else -> "other" }
            assertEquals(label(key), loader.call("classify", x, key))
            for ((index, site) in comparisons.withIndex()) {
                activeMutant = site.id
                val first = (1..3).firstOrNull { if (it == index + 1) key != it else key == it }
                assertEquals(label(first), loader.call("classify", x, key))
            }
        }
    }

    @Test
    fun constantSwitchKeysCountOnceAtThePointLimit(@TempDir dir: File) {
        // The three additions in the keys fold before switch lowering. Counting them again
        // would displace the last comparisons from a method with exactly 500 sites.
        val source = """
            fun choose(x: Int): String {
                var z = x
                ${"z += 1; ".repeat(497)}
                return if (z == 1 + 2) "A" else if (z == 2 + 3) "B" else if (z == 3 + 4) "C" else "D"
            }
        """.trimIndent()
        val catalog = File(dir, "keys.tsv")
        val loader = compile(source, catalog)
        val sites = MutantCatalog.read(catalog)
        assertEquals(497, sites.count { it.operator == "ReplaceArithmetic" })
        val keys = sites.filter { it.operator == "NegateEquality" }
        assertEquals(3, keys.size)
        assertTrue(File(dir, SCOPE_FILE_NAME).readLines().none { it.startsWith("size_limit\t") })
        assertEquals("A", loader.call("choose", 3 - 497))
        assertEquals("C", loader.call("choose", 7 - 497))
        activeMutant = keys.maxBy { it.column }.id
        assertEquals("D", loader.call("choose", 7 - 497))
    }
}
