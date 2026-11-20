package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.InvocationTargetException

/**
 * enum 대상 `when`에 리터럴 키와 런타임 키(프로퍼티·getter·companion)가 섞일 때 키마다 하나씩 변이하는지 봄.
 *
 * 켠 ID는 그 키 하나만 `!=`로 바꾼 같은 `when`과 같아야 함. 모든 ID를 끄거나 무관한 ID를 켜면 일반 빌드와 값·예외·getter 호출
 * 흔적이 같아야 함. 선언상 non-null인 enum에 제네릭으로 널을 넣으면 평소 빌드가 getter보다 먼저 NPE를 낼 수도 있어서, 그럴 때는
 * 켠 ID도 같은 NPE와 흔적이어야 하고 아니면 직접 편집본과 같아야 함.
 */
class MixedPropertyWhenTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    private class Group(val keys: List<String>, val guard: String? = null)

    /**
     * `when ($subject)`. 분기마다 [groups]의 키들(쉼표로 묶고 guard가 있을 수 있음)과 본문 `g<번호>`이고 else는 `D`임.
     * [member]이면 `Holder`의 멤버(private 프로퍼티를 읽으려고), 아니면 `Holder`를 첫 인자로 받는 최상위 함수.
     * [before]개의 선행 비교(`if`)를 앞에 두면 `when`이 예산 한도에 걸리는 위치를 정할 수 있음.
     */
    private class Shape(
        val name: String,
        val param: String,
        val subject: String,
        val groups: List<Group>,
        val inputs: (ClassLoader) -> List<List<Any?>>,
        val member: Boolean = false,
        val before: Int = 0,
        val forged: Boolean = false,
    ) {
        val keys get() = groups.flatMap { it.keys }
        private val params = listOfNotNull("h: Holder".takeUnless { member }, param.ifEmpty { null }).joinToString(", ")

        fun source(): String {
            val branches = groups.withIndex().joinToString("; ") { (i, group) ->
                group.keys.joinToString(", ") + (group.guard?.let { " if $it" } ?: "") + " -> hit(\"g$i\")"
            }
            val body = "when ($subject) { $branches; else -> hit(\"D\") }"
            if (before == 0) return "fun $name($params): String = $body // $name"
            return "fun $name($params): String {\n" + (0 until before).joinToString("\n") { "if (n > $it) sink++" } +
                "\nreturn $body // $name\n}"
        }

        /** [flipped]번째 키(소스 순서)만 `!=`로 바꾼 직접 편집본. 대상은 한 번만 평가함. */
        fun oracle(flipped: Int): String {
            var flat = 0
            val branches = groups.withIndex().joinToString("; ") { (i, group) ->
                val tests = group.keys.joinToString(" || ") { if (flat++ == flipped) "s != $it" else "s == $it" }
                (group.guard?.let { "($tests) && $it" } ?: tests) + " -> hit(\"g$i\")"
            }
            return "fun ${name}Flip$flipped($params): String { val s = $subject; return when { $branches; else -> hit(\"D\") } }"
        }
    }

    private val header = """
        enum class E { A, B, C }
        var sink = 0
        val trace = StringBuilder()
        @Suppress("mutakt") fun resetTrace() { trace.clear() }
        @Suppress("mutakt") fun getTraceText() = trace.toString()
        @Suppress("mutakt") fun hit(label: String): String { trace.append(label); return label }
        @Suppress("mutakt") fun probe(on: Boolean): Boolean { trace.append("p"); return on }
        @Suppress("mutakt", "UNCHECKED_CAST") fun <T> hole(): T = null as T
    """.trimIndent()

    private fun enums(loader: ClassLoader) = loader.loadClass("E").enumConstants.toList()
    private val actual = { l: ClassLoader -> enums(l).map { listOf(it) } }
    private val nullable = { l: ClassLoader -> (enums(l) + null).map { listOf(it) } }
    private val withCount = { l: ClassLoader -> enums(l).map { listOf(it, 0) } }
    private val none = { _: ClassLoader -> listOf(emptyList<Any?>()) }

    private fun keys(vararg keys: String) = keys.map { Group(listOf(it)) }

    private val shapes = listOf(
        // 리터럴만: 실제 A·B·C와 null.
        Shape("literals", "e: E?", "e", keys("E.A", "E.B", "E.C", "null"), nullable),
        // 같은 값(B)의 런타임 키가 리터럴과 되풀이됨. 앞 키를 뒤집으면 뒤의 같은 값 분기가 이어받음.
        Shape("repeated", "e: E", "e", keys("E.B", "h.plain", "E.B", "h.plain"), actual),
        // 부작용이 있는 getter 키가 `E.A` 뒤와 앞에 있음. 흔적 `O`의 횟수와 순서가 같아야 함.
        Shape("getterAfter", "e: E", "e", keys("E.A", "h.open", "E.C"), actual),
        Shape("getterBefore", "e: E", "e", keys("h.open", "E.A", "E.C"), actual),
        Shape("jvmField", "e: E", "e", keys("E.A", "h.field", "E.C"), actual),
        Shape("outsideCompanion", "e: E", "e", keys("E.A", "Holder.shared", "Holder.jshared"), actual),
        // 멤버 함수 안에서만 읽는 private 프로퍼티와 companion.
        Shape("privateKey", "e: E", "e", keys("E.A", "hidden", "E.C"), actual, member = true),
        Shape("insideCompanion", "e: E", "e", keys("E.A", "shared", "jshared"), actual, member = true),
        // 쉼표로 묶은 키, guard가 거짓이면 다음 분기를 이어서 검사함, null 키.
        Shape(
            "grouped", "e: E?", "e",
            listOf(
                Group(listOf("E.A", "Holder.jshared")), Group(listOf("E.B"), "probe(false)"), Group(listOf("E.B")),
                Group(listOf("null", "h.open")),
            ),
            nullable,
        ),
        // 예산: 선행 비교 499개에 키 셋이면 한 자리만 남아 첫 키 `E.A`까지만 변이하고 `h.open`은 그대로 둠.
        Shape("leading", "e: E, n: Int", "e", keys("E.A", "h.open", "E.C"), withCount, before = 499),
        // 선언상 non-null인 enum에 실제 널. 평소 빌드가 getter보다 먼저 NPE를 낼 수 있음.
        Shape("forgedAfter", "", "hole<E>()", keys("E.A", "h.open", "E.C"), none, forged = true),
        Shape("forgedBefore", "", "hole<E>()", keys("h.open", "E.A", "E.C"), none, forged = true),
        Shape("forgedField", "", "hole<E>()", keys("E.A", "h.field", "E.C"), none, forged = true),
        Shape("forgedLeading", "n: Int", "hole<E>()", keys("E.A", "h.open", "E.C"), { listOf(listOf(0)) }, before = 499, forged = true),
    )

    @Test
    fun `runtime enum keys match one-key edits and forged nulls keep the regular build's failure point`(@TempDir dir: File) {
        fun build(withOracles: Boolean): String {
            val members = shapes.filter { it.member }
            val oracles = if (withOracles) shapes.associateWith { s -> s.keys.indices.map { s.oracle(it) } } else emptyMap()
            val holder = """
                class Holder {
                    val plain = E.B
                    val open: E get() { trace.append("O"); return E.B }
                    private val hidden = E.B
                    @JvmField val field = E.B
                    companion object { val shared = E.B; @JvmField val jshared = E.C }
            """.trimIndent() + "\n" + members.flatMap { listOf(it.source()) + oracles[it].orEmpty() }.joinToString("\n") + "\n}"
            val top = shapes.filterNot { it.member }.flatMap { listOf(it.source()) + oracles[it].orEmpty() }
            return (listOf(header, holder) + top).joinToString("\n")
        }
        val source = build(withOracles = false)
        val regular = compile(build(withOracles = true), enabled = false)
        val catalog = File(dir, "mutants.tsv")
        val instrumented = compile(source, catalog)
        val mutants = MutantCatalog.read(catalog)
        val lines = source.lines()

        fun sitesOf(shape: Shape) = mutants.filter { lines[it.line - 1].endsWith("// ${shape.name}") }.sortedBy { it.column }
        // 키의 열: 소스에서 키가 시작하는 자리. 되풀이된 키도 앞에서부터 차례로 찾음.
        fun columnsOf(shape: Shape): List<Int> {
            val line = lines.single { it.endsWith("// ${shape.name}") }
            var from = line.indexOf("{", line.indexOf("when ("))
            return shape.keys.map { key -> line.indexOf(key, from).also { from = it + key.length } + 1 }
        }

        // 한도 안의 `when`은 키마다 NegateEquality 하나이고, 한 자리만 남은 `leading`은 첫 키만 가짐.
        for (shape in shapes) {
            val columns = columnsOf(shape)
            val expected = if (shape.before > 0) columns.take(1) else columns
            assertEquals(expected, sitesOf(shape).map { it.column }, shape.name)
            assertTrue(sitesOf(shape).all { it.operator == "NegateEquality" }, shape.name)
        }

        for (id in listOf(NO_MUTANT, ":other#1")) {
            activeMutant = id
            for (shape in shapes) for (args in shape.inputs(regular).zip(shape.inputs(instrumented))) {
                assertEquals(observe(regular, shape, shape.name, args.first), observe(instrumented, shape, shape.name, args.second), "${shape.name} $id ${args.second}")
            }
        }

        for (shape in shapes) {
            val columns = columnsOf(shape)
            for (site in sitesOf(shape)) {
                activeMutant = site.id
                val flipped = columns.indexOf(site.column)
                for ((plain, mutated) in shape.inputs(regular).zip(shape.inputs(instrumented))) {
                    val original = observe(regular, shape, shape.name, plain)
                    // 평소 빌드가 getter 같은 키 평가보다 먼저 NPE를 냈다면 켠 변이도 같은 NPE에 같은 흔적이어야 함. 아니면 직접 편집본과 같음.
                    val threwFirst = shape.forged && original.first == "java.lang.NullPointerException" && "O" !in (original.second as String)
                    val expected = if (threwFirst) original else observe(regular, shape, "${shape.name}Flip$flipped", plain)
                    assertEquals(expected, observe(instrumented, shape, shape.name, mutated), "${shape.name} key $flipped $mutated")
                }
            }
        }

        // 고정 기대값: getter 흔적의 횟수·순서와 guard가 거짓일 때의 이어짐. `E.B`는 getter(`open`)의 값이기도 함.
        activeMutant = NO_MUTANT
        val b = enums(instrumented)[1]
        assertEquals("g1" to "Og1", observe(instrumented, shapes.single { it.name == "getterAfter" }, "getterAfter", listOf(b)))
        assertEquals("g0" to "Og0", observe(instrumented, shapes.single { it.name == "getterBefore" }, "getterBefore", listOf(b)))
        // `E.B if probe(false)`가 거짓이라 다음 `E.B` 분기 g2로 이어감.
        assertEquals("g2" to "pg2", observe(instrumented, shapes.single { it.name == "grouped" }, "grouped", listOf(b)))
    }

    @Test
    fun `a private or JvmField key with a comparison in the else result keeps the regular build's null failure`(@TempDir dir: File) {
        // 유일한 case 키가 같은 클래스의 private val이나 @JvmField이고, else 결과에 `s == E.A`가 직접 있거나 `if (on)` 안에 중첩됨.
        // 평소 빌드가 결과의 비교까지 ordinal 비교로 바꿔 `hole<E>()`의 널에서 먼저 NPE를 내는지는 실제로 재서 정함:
        // NPE면 켠 ID도 같은 NPE와 흔적이고, 아니면 그 비교 하나만 뒤집은 직접 편집본과 같음.
        class Fn(val name: String, val key: String, val result: String, val forged: Boolean) {
            val params get() = if (forged) "on: Boolean" else "e: E, on: Boolean"
            val subject get() = if (forged) "hole<E>()" else "e"
            fun source() = "    fun $name($params): Boolean = when (val s = $subject) { $key -> matched(); " +
                "else -> ${result.replace("OP", "==")} } // $name"
            /** 키 비교 또는 결과의 비교 하나만 `!=`로 바꾼 직접 편집본. */
            fun oracle(flipKey: Boolean) = "    fun ${name}Flip${if (flipKey) "Key" else "Cmp"}($params): Boolean { val s = $subject; " +
                "return when { s ${if (flipKey) "!=" else "=="} $key -> matched(); " +
                "else -> ${result.replace("OP", if (flipKey) "==" else "!=")} } }"
        }
        val direct = "s OP E.A"
        val nested = "if (on) s OP E.A else false"
        val fns = listOf(
            Fn("privateForged", "hidden", direct, forged = true), Fn("privateOk", "hidden", direct, forged = false),
            Fn("fieldForged", "field", nested, forged = true), Fn("fieldOk", "field", nested, forged = false),
        )
        fun holder(extra: List<String>) = header + "\n@Suppress(\"mutakt\") fun matched(): Boolean { hit(\"key\"); return true }\n" +
            "class Holder {\n    private val hidden = E.B\n    @JvmField val field = E.B\n" +
            (fns.map { it.source() } + extra).joinToString("\n") + "\n}"
        val source = holder(emptyList())
        val regular = compile(holder(fns.flatMap { listOf(it.oracle(true), it.oracle(false)) }), enabled = false)
        val catalog = File(dir, "mutants.tsv")
        val instrumented = compile(source, catalog)
        val mutants = MutantCatalog.read(catalog)
        val lines = source.lines()

        fun run(loader: ClassLoader, name: String, args: List<Any?>): Pair<Any?, Any?> {
            val holder = loader.loadClass("Holder").getConstructor().newInstance()
            loader.call("resetTrace")
            val result = try {
                holder.javaClass.methods.single { it.name == name }.invoke(holder, *args.toTypedArray())
            } catch (ex: InvocationTargetException) { ex.targetException.javaClass.name }
            return result to loader.call("getTraceText")
        }
        fun inputs(fn: Fn, loader: ClassLoader) =
            if (fn.forged) listOf(false, true).map { listOf<Any?>(it) } else enums(loader).flatMap { e -> listOf(false, true).map { listOf(e, it) } }
        val npe = "java.lang.NullPointerException"

        for (fn in fns) {
            val line = lines.single { it.endsWith("// ${fn.name}") }
            val sites = mutants.filter { lines[it.line - 1] == line && it.operator == "NegateEquality" }.sortedBy { it.column }
            assertEquals(2, sites.size, fn.name)
            val elseColumn = line.indexOf("else") + 1
            for ((plain, mutated) in inputs(fn, regular).zip(inputs(fn, instrumented))) {
                val original = run(regular, fn.name, plain)
                assertEquals(fn.forged, original.first == npe, "${fn.name} $plain: $original")
                for (id in listOf(NO_MUTANT, ":other#1", "#99999")) {
                    activeMutant = id
                    assertEquals(original, run(instrumented, fn.name, mutated), "${fn.name} $id $mutated")
                }
                for (site in sites) {
                    activeMutant = site.id
                    val flipKey = site.column < elseColumn
                    val expected = if (original.first == npe) original else run(regular, fn.name + "Flip" + if (flipKey) "Key" else "Cmp", plain)
                    assertEquals(expected, run(instrumented, fn.name, mutated), "${fn.name} ${if (flipKey) "key" else "result"} $mutated")
                }
            }
        }
    }

    private fun observe(loader: ClassLoader, shape: Shape, name: String, args: List<Any?>): Pair<Any?, Any?> {
        val holder = loader.loadClass("Holder").getConstructor().newInstance()
        loader.call("resetTrace")
        val result = try {
            if (shape.member) holder.javaClass.methods.single { it.name == name }.invoke(holder, *args.toTypedArray())
            else loader.call(name, holder, *args.toTypedArray())
        } catch (ex: InvocationTargetException) { ex.targetException.javaClass.name }
        return result to loader.call("getTraceText")
    }
}
