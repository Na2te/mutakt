package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.Opcodes
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import org.jetbrains.org.objectweb.asm.tree.MethodInsnNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.InvocationTargetException

/**
 * `when`의 `else if` 조건에 사용자가 직접 쓴 `&&`·`||`와 enum 키 중복·guard가 소스 기원대로 변이되는지 봄.
 *
 * 직접 쓴 논리 연산자를 바꾼 Kotlin과 변이체의 동작을 비교함. 스마트 캐스트가 사라져 컴파일할 수 없는 `cast`의 변경은 제외함.
 * 쉼표 키(`1, 2`)와 `1 if guard`로
 * 컴파일러가 이은 연결은 받지 않음. 모든 ID를 끈 빌드는 일반 빌드와 값·예외·부작용·switch와 `ordinal()` 읽기가 같아야 함.
 */
class WhenGuardSourceTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    private val source = """
        enum class E { A, B, C }
        val trace = StringBuilder()
        @Suppress("mutakt") fun resetTrace() { trace.clear() }
        @Suppress("mutakt") fun getTraceText() = trace.toString()
        @Suppress("mutakt", "UNCHECKED_CAST") fun <T> hole(): T = null as T
        @Suppress("mutakt") fun probe(on: Boolean): Boolean { trace.append("g"); return on }
        fun written(x: Int, on: Boolean) = when (val y = x) { 0 -> "Z"; else if (y == 1) /* || */ && on -> "Y"; else -> "D" }
        fun orSplit(x: Int) = when (val y = x) { 0 -> "Z"; else if (y == 1 || y == 2) -> "Y"; else -> "D" }
        fun commas(x: Int) = when (x) { 1 /* || */, 2 -> "G"; 3 -> "T"; else -> "D" }
        fun guarded(x: Int, on: Boolean) = when (x) { 1 /* && */ if on -> "G"; 3 -> "T"; else -> "D" }
        fun dup(e: E) = when (e) { E.A if probe(false) -> "guarded"; E.A -> "a"; E.B -> "b"; else -> "other" }
        fun dupNull(e: E?) = when (e) { E.A if probe(false) -> "guarded"; E.A -> "a"; E.B -> "b"; else -> "other" }
        fun brokenDup() = when (hole<E>()) { E.A if probe(false) -> "guarded"; E.A -> "a"; E.B -> "b"; else -> "other" }
        fun enumOnly(e: E, on: Boolean) = when (val y = e) { else if y == E.A && probe(on) -> "A"; else -> "other" }
        fun enumKey(e: E, on: Boolean) = when (val y = e) { E.B -> "B"; else if y == E.A && probe(on) -> "A"; else -> "other" }
        fun brokenOnly(on: Boolean) = when (val y = hole<E>()) { else if y == E.A && probe(on) -> "A"; else -> "other" }
        fun brokenKey(on: Boolean) = when (val y = hole<E>()) { E.B -> "B"; else if y == E.A && probe(on) -> "A"; else -> "other" }
        fun cast(x: Any): String = try { when (val y = x) { 0 -> "zero"; else if y is String && y.length > 0 -> "text"; else -> "other" } } catch (e: ClassCastException) { "CCE" }
    """.trimIndent()

    private val xs = (0..3).toList()
    private val flags = listOf(false, true)
    private fun enums(loader: ClassLoader) = loader.loadClass("E").enumConstants.toList()

    @Test
    fun enumAndLiteralDispatchKeepSkippedConditionsIntact(@TempDir dir: File) {
        val source = """
            enum class E { A, B, C }
            fun narrow(e: E?) = when (val y = e) { E.B -> "B"; else if y == E.A && y.name.isNotEmpty() -> "A"; else -> "-" }
            fun suppressed(e: E?) = when (val y = e) { E.B -> "B"; else if @Suppress("mutakt") (y == E.A && y != null) -> "A"; else -> "-" }
            fun dead(e: E?) = if (false) when (val y = e) { E.B -> "B"; else if y == E.A && e != null -> "A"; else -> "-" } else "dead"
            fun literal(n: Int) = when { @Suppress("mutakt") (n == 1 || n == 2) -> "pair"; n == 3 -> "three"; else -> "-" }
            fun live(e: E, on: Boolean) = when (val y = e) { E.B -> "B"; else if y == E.A && on -> "A"; else -> "-" }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val plain = compile(source, enabled = false)
        val active = compile(source, catalog, followingPlugin = testFilePlugin(dir, CheckGuardStorage::class.java))
        val logical = MutantCatalog.read(catalog).filter { it.operator == "ReplaceLogical" }
        assertTrue(logical.any { it.line == 6 }, logical.toString())
        assertTrue(logical.none { it.line in listOf(2, 3, 5) }, logical.toString())
        val skipped = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }
            .filter { it[0] == "smart_cast_skipped" && it[3] == "ReplaceLogical" }
        assertEquals(listOf("2"), skipped.map { it[2] })
        assertEquals("column=" + (source.lines()[1].indexOf("&&") + 1), skipped.single()[4])
        for (name in listOf("narrow", "suppressed", "dead")) {
            fun results(loader: ClassLoader) = (enums(loader) + null).map { loader.outcome(name, it) }
            assertEquals(results(plain), results(active), name)
            assertEquals(shape(plain, name), shape(active, name), name)
        }
        for (n in 0..4) assertEquals(plain.call("literal", n), active.call("literal", n))
    }

    /** 함수별 호출 인자. 열거값은 호출할 로더의 것이어야 해서 로더를 받음. */
    private val argSets: Map<String, (ClassLoader) -> List<List<Any?>>> = mapOf(
        "written" to { _ -> xs.flatMap { x -> flags.map { listOf(x, it) } } },
        "orSplit" to { _ -> xs.map { listOf(it) } },
        "commas" to { _ -> xs.map { listOf(it) } },
        "guarded" to { _ -> xs.flatMap { x -> flags.map { listOf(x, it) } } },
        "dup" to { l -> enums(l).map { listOf(it) } },
        "dupNull" to { l -> (listOf<Any?>(null) + enums(l)).map { listOf(it) } },
        "brokenDup" to { _ -> listOf(emptyList()) },
        "enumOnly" to { l -> enums(l).flatMap { e -> flags.map { listOf(e, it) } } },
        "enumKey" to { l -> enums(l).flatMap { e -> flags.map { listOf(e, it) } } },
        "brokenOnly" to { _ -> flags.map { listOf(it) } },
        "brokenKey" to { _ -> flags.map { listOf(it) } },
        "cast" to { _ -> listOf<Any>(0, 5, "a", "").map { listOf(it) } },
    )

    @Test
    fun `written logic and repeated enum keys follow their source while generated links stay unmutated`(@TempDir dir: File) {
        val lines = source.lines()
        fun lineOf(name: String) = lines.indexOfFirst { it.startsWith("fun $name(") } + 1
        fun text(name: String) = lines[lineOf(name) - 1]
        // 직접 편집본: 소스의 한 연산자만 바꾼 같은 함수.
        val edits = mapOf("written" to ("&&" to "||"), "orSplit" to ("||" to "&&"), "enumOnly" to ("&&" to "||"),
            "enumKey" to ("&&" to "||"), "brokenOnly" to ("&&" to "||"), "brokenKey" to ("&&" to "||"))
            .mapValues { (name, swap) -> text(name).replace("fun $name(", "fun ${name}Edit(").replace(swap.first, swap.second) }
        // 같은 `when`에서 키 하나만 `!=`로 바꾼 직접 편집본. 키는 앞의 `E.A if guard`, `E.A`, `E.B` 순서임.
        val keys = listOf(Triple("E.A", " && probe(false)", "guarded"), Triple("E.A", "", "a"), Triple("E.B", "", "b"))
        val shapes = mapOf("dup" to ("e: E" to "e"), "dupNull" to ("e: E?" to "e"))
        val flips = shapes.flatMap { (name, shape) ->
            keys.indices.map { flipped ->
                val branches = keys.mapIndexed { i, (key, guard, label) -> "s ${if (i == flipped) "!=" else "=="} $key$guard -> \"$label\"" }
                "fun ${name}Flip$flipped(${shape.first}) = run { val s = ${shape.second}; when { ${branches.joinToString("; ")}; else -> \"other\" } }"
            }
        }
        val regular = compile((listOf(source) + edits.values + flips).joinToString("\n"), enabled = false)
        val catalog = File(dir, "mutants.tsv")
        val instrumented = compile(source, catalog)
        val mutants = MutantCatalog.read(catalog)
        fun sites(name: String, operator: String) = mutants.filter { it.line == lineOf(name) && it.operator == operator }

        // 직접 쓴 `&&`·`||`는 하나씩이고 `,`와 guard가 만든 연결은 없음.
        for (name in argSets.keys) {
            assertEquals(if (name in edits) 1 else 0, sites(name, "ReplaceLogical").size, name)
        }

        // 모든 ID를 끄거나 무관한 ID를 켜면 일반 빌드와 같음. 값과 예외와 부작용 흔적을 봄.
        for (id in listOf(NO_MUTANT, ":other#1")) {
            activeMutant = id
            for ((name, args) in argSets) {
                for ((plain, mutated) in args(regular) zip args(instrumented)) {
                    assertEquals(observe(regular, name, plain), observe(instrumented, name, mutated), "$name $id $mutated")
                }
            }
        }
        // switch와 `ordinal()` 읽기도 일반 빌드와 같아야 함. 직접 쓴 `&&`를 복원해도 조건 모양이 바뀌지 않음.
        for (name in argSets.keys) assertEquals(shape(regular, name), shape(instrumented, name), name)

        // 직접 쓴 연산자를 켜면 그 연산자만 바꾼 Kotlin과 같음. 비정상 null에서 오른쪽(guard)이 도는지도 여기서 드러남.
        for (name in edits.keys) {
            activeMutant = sites(name, "ReplaceLogical").single().id
            for ((plain, mutated) in argSets.getValue(name)(regular) zip argSets.getValue(name)(instrumented)) {
                assertEquals(observe(regular, "${name}Edit", plain), observe(instrumented, name, mutated), "$name $mutated")
            }
        }

        // 같은 enum 키가 두 번 나오면 각 위치가 독립된 비교이고, guard가 거짓이면 다음 `E.A`를 다시 검사함.
        activeMutant = NO_MUTANT
        assertEquals("a" to "g", observeOne(instrumented, "dup", enums(instrumented)[0]))
        assertEquals("b" to "", observeOne(instrumented, "dup", enums(instrumented)[1]))
        assertEquals("other" to "", observeOne(instrumented, "dupNull", null))
        val texts = listOf("E.A if", "E.A ->", "E.B ->")
        for (name in shapes.keys + "brokenDup") {
            val line = text(name)
            var from = line.indexOf("when (")
            val columns = texts.map { key -> line.indexOf(key, from).also { from = it + key.length } + 1 }
            val found = sites(name, "NegateEquality")
            assertEquals(columns, found.map { it.column }, name)
            for (site in found) {
                activeMutant = site.id
                val flipped = columns.indexOf(site.column)
                for ((plain, mutated) in argSets.getValue(name)(regular) zip argSets.getValue(name)(instrumented)) {
                    // The non-null enum's original dispatch reads ordinal before the first key or guard.
                    // A subjectless comparison would omit that read for a forged null.
                    val expected = if (name == "brokenDup") "java.lang.NullPointerException" to ""
                        else observe(regular, "${name}Flip$flipped", plain)
                    assertEquals(expected, observe(instrumented, name, mutated), "$name key $flipped $mutated")
                }
            }
        }

        val failedEdit = assertThrows(IllegalStateException::class.java) {
            compile(text("cast").replace("&&", "||"), enabled = false)
        }
        assertTrue(failedEdit.message.orEmpty().contains("unresolved reference 'length'", ignoreCase = true), failedEdit.message)
        val skip = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }
            .single { it[0] == "smart_cast_skipped" && it[2] == lineOf("cast").toString() && it[3] == "ReplaceLogical" }
        assertEquals("column=${text("cast").indexOf("&&") + 1}", skip[4])
        activeMutant = NO_MUTANT
        assertEquals(listOf("zero", "other", "text", "other"), listOf<Any>(0, 5, "a", "").map { instrumented.call("cast", it) })
    }

    private fun observe(loader: ClassLoader, name: String, args: List<Any?>): Pair<Any?, Any?> {
        loader.call("resetTrace")
        val result = try { loader.call(name, *args.toTypedArray()) } catch (ex: InvocationTargetException) { ex.targetException.javaClass.name }
        return result to loader.call("getTraceText")
    }

    private fun observeOne(loader: ClassLoader, name: String, arg: Any?) = observe(loader, name, listOf(arg))

    /** 메서드가 switch를 쓰는지와 `ordinal()`을 읽는지. */
    private fun shape(loader: ClassLoader, name: String): Pair<Boolean, Boolean> {
        val node = ClassNode(Opcodes.ASM9)
        loader.getResourceAsStream("SourceKt.class")!!.use { ClassReader(it.readBytes()).accept(node, 0) }
        val instructions = node.methods.single { it.name == name }.instructions
        val switch = instructions.any { it.opcode == Opcodes.TABLESWITCH || it.opcode == Opcodes.LOOKUPSWITCH }
        val ordinal = instructions.any { it is MethodInsnNode && it.name == "ordinal" }
        return switch to ordinal
    }

    @Test
    fun aNullKeyGuardRunsOnlyAfterTheKeyMatches(@TempDir dir: File) {
        val header = """
            enum class Pick { A, B }
            val trace = StringBuilder()
            @Suppress("mutakt") fun guard(on: Boolean): Boolean { trace.append("g"); return on }
            @Suppress("mutakt") fun select(index: Int): Pick? {
                trace.clear()
                trace.append("s")
                return listOf(null, Pick.A, Pick.B)[index]
            }
        """.trimIndent()
        val body = """
            fun choose(index: Int, on: Boolean): String {
                val value = when (select(index)) {
                    null if guard(on) -> "hit"
                    null -> "empty"
                    Pick.A -> "first"
                    else -> "other"
                }
                return value + trace.toString()
            }
        """.trimIndent()
        val flipped = """
            fun choose(index: Int, on: Boolean): String {
                val item = select(index)
                val value = when {
                    item != null && guard(on) -> "hit"
                    item == null -> "empty"
                    item == Pick.A -> "first"
                    else -> "other"
                }
                return value + trace.toString()
            }
        """.trimIndent()
        val source = "$header\n$body"
        val catalog = File(dir, "null-guard.tsv")
        val original = compile(source, enabled = false)
        val edited = compile("$header\n$flipped", enabled = false)
        val measured = compile(source, catalog)
        val line = source.lines().indexOfFirst { "null if" in it } + 1
        val site = MutantCatalog.read(catalog).single { it.operator == "NegateEquality" && it.line == line }
        for (index in 0..2) for (on in listOf(false, true)) {
            activeMutant = NO_MUTANT
            assertEquals(original.call("choose", index, on), measured.call("choose", index, on))
            activeMutant = site.id
            assertEquals(edited.call("choose", index, on), measured.call("choose", index, on))
        }
    }

    @Test
    fun inlineKeyDeclarationsKeepNativeDispatchAndWrittenShortCircuiting(@TempDir dir: File) {
        val source = """
            enum class Pick { A, B, C }
            val trace = StringBuilder()
            @Suppress("mutakt") inline fun key(): Pick {
                val token = object { val value = Pick.B }
                trace.append("k")
                return token.value
            }
            @Suppress("mutakt") fun test(on: Boolean): Boolean { trace.append("t"); return on }
            fun choose(index: Int, on: Boolean): String {
                trace.clear()
                val value = when (val pick = Pick.entries[index]) {
                    key() -> pick == Pick.A || test(on)
                    Pick.A -> test(on)
                    else -> pick == Pick.C && test(on)
                }
                return trace.toString() + value
            }
        """.trimIndent()
        val catalog = File(dir, "inline-key.tsv")
        val original = compile(source, enabled = false)
        val measured = compile(source, catalog)
        val sites = MutantCatalog.read(catalog)
        val skipped = File(dir, SCOPE_FILE_NAME).readLines().filter { it.startsWith("dispatch_skipped\t") }
        assertTrue(skipped.any { "declaration in dispatch" in it }, skipped.toString())
        for (index in 0..2) for (on in listOf(false, true)) {
            assertEquals(original.call("choose", index, on), measured.call("choose", index, on))
        }
        for (op in listOf("&&", "||")) {
            val line = source.lines().indexOfFirst { op in it } + 1
            val site = sites.single { it.operator == "ReplaceLogical" && it.line == line }
            val edited = compile(source.replace(op, if (op == "&&") "||" else "&&"), enabled = false)
            activeMutant = site.id
            for (index in 0..2) for (on in listOf(false, true)) {
                assertEquals(edited.call("choose", index, on), measured.call("choose", index, on))
            }
        }
    }

    @Test
    fun anInlineGetterAndGuardKeepTheNativeEnumDispatch(@TempDir dir: File) {
        val source = """
            enum class Pick { A, B }
            @Suppress("mutakt") inline val dynamic: Pick
                get() {
                    val carrier = object { val key = Pick.A }
                    return carrier.key
                }
            fun choose(index: Int, accepted: Boolean): String =
                when (Pick.entries[index]) {
                    dynamic -> "first"
                    Pick.B if accepted -> "second"
                    else -> "other"
                }
        """.trimIndent()
        val catalog = File(dir, "getter.tsv")
        val loader = compile(source, catalog)
        val scope = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }
        val key = source.lines().indexOfFirst { "dynamic ->" in it }
        val skipped = scope.single { it[0] == "dispatch_skipped" && it[2].toInt() == key + 1 }
        val column = source.lines()[key].indexOf("dynamic") + 1
        assertTrue(skipped[4].startsWith("column=$column;"), skipped.toString())
        assertTrue("declaration in dispatch" in skipped[4], skipped.toString())
        assertTrue(MutantCatalog.read(catalog).none { it.operator == "NegateEquality" })
        assertEquals("first", loader.call("choose", 0, false))
        assertEquals("second", loader.call("choose", 1, true))
        assertEquals("other", loader.call("choose", 1, false))
    }
}
