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

/**
 * String·String?·UInt 키의 `when`에서 키마다 NegateEquality 하나를 받고, 켜면 그 키 하나만 `!=`로 바꾼 Kotlin과 같은지 봄.
 *
 * 쉼표가 만든 합성 OR에는 ID가 없어 ID 수는 키 수와 같음. 중복 키도 각각 ID를 받아서, 앞의 키를 뒤집으면 뒤의 같은 키로
 * 넘어감. 모든 ID를 끈 빌드는 일반 빌드와 값·예외·흔적·switch가 같아야 함.
 */
class SwitchKeyMutationTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    @Test
    fun aNullOnlyKeyOnANotNullJavaStringRemainsEditable(@TempDir dir: File) {
        val source = """
            fun pick() = when (dev.mutakt.compiler.JavaStrings.lyingNotNull()) {
                null -> "absent"
                else -> "present"
            }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val keys = MutantCatalog.read(catalog)
        assertEquals(listOf("NegateEquality" to 2), keys.map { it.operator to it.line })
        assertEquals("absent", loader.call("pick"))
        activeMutant = keys.single().id
        assertEquals("present", loader.call("pick"))
    }

    /** `when ($subject)`. 분기마다 쉼표로 묶은 [groups]의 키들과 본문 하나. 본문은 `g<번호>`, else는 `D`를 남김. */
    private class Shape(val name: String, val param: String, val subject: String, val groups: List<List<String>>) {
        val keys get() = groups.flatten()

        fun source() = "fun $name($param): String = when ($subject) { " +
            groups.withIndex().joinToString("; ") { (i, keys) -> "${keys.joinToString(", ")} -> hit(\"g$i\")" } +
            "; else -> hit(\"D\") }"

        /** [flipped]번째 키(소스 순서)만 `!=`로 바꾼 직접 편집본. 대상은 한 번만 계산하고 타입은 원래와 같음. */
        fun oracle(flipped: Int): String {
            var flat = 0
            val branches = groups.withIndex().joinToString("; ") { (i, keys) ->
                keys.joinToString(" || ") { if (flat++ == flipped) "s != $it" else "s == $it" } + " -> hit(\"g$i\")"
            }
            return "fun ${name}Flip$flipped($param): String { val s = $subject; return when { $branches; else -> hit(\"D\") } }"
        }
    }

    private val header = """
        const val BASE_U = 5u
        val trace = StringBuilder()
        @Suppress("mutakt") fun resetTrace() { trace.clear() }
        @Suppress("mutakt") fun getTraceText() = trace.toString()
        @Suppress("mutakt") fun hit(label: String): String { trace.append(label); return label }
        @Suppress("mutakt", "UNCHECKED_CAST") fun <T> hole(): T = null as T
        @Suppress("mutakt") fun sub(s: String): String { trace.append("S"); return s }
        @Suppress("mutakt") fun subN(s: String?): String? { trace.append("S"); return s }
        @Suppress("mutakt") fun subU(u: UInt): UInt { trace.append("S"); return u }
    """.trimIndent()

    private fun strings(vararg keys: String) = keys.map { listOf(it) }

    @Test
    fun `string and unsigned keys each get one id and match one-key edits`(@TempDir dir: File) {
        val shapes = listOf(
            // "Aa"와 "BB"는 해시가 같고 해시가 셋 이상이라 true switch임.
            Shape("hashes", "p: String", "sub(p)", strings("\"Aa\"", "\"BB\"", "\"c\"", "\"d\"")),
            // 해시가 둘뿐이면 백엔드가 if 사슬로 만듦.
            Shape("twoHashes", "p: String", "sub(p)", strings("\"Aa\"", "\"BB\"", "\"c\"")),
            Shape("nullable", "p: String?", "subN(p)", strings("\"a\"", "\"b\"", "\"c\"", "null")),
            // 뒤 분기의 같은 키, 한 분기 안에서 되풀이한 키.
            Shape("duplicateLater", "p: String", "sub(p)", strings("\"a\"", "\"b\"", "\"a\"")),
            Shape("duplicateInGroup", "p: String", "sub(p)", listOf(listOf("\"a\"", "\"b\"", "\"a\""), listOf("\"c\""))),
            // UInt는 최상위 함수 이름이 바뀌지 않게 Int로 받아 변환함. 상위 비트 키와 접히는 키를 포함함.
            Shape("unsigned", "n: Int", "subU(n.toUInt())", strings("0u", "UInt.MAX_VALUE", "0x80000000u", "BASE_U + 1u")),
        )
        val forged = listOf(
            Shape("forgedJava", "", "dev.mutakt.compiler.JavaStrings.lyingNotNull()", strings("\"Aa\"", "\"BB\"", "\"c\"", "\"d\"")),
            Shape("forgedKotlin", "", "hole<String>()", strings("\"Aa\"", "\"BB\"", "\"c\"", "\"d\"")),
        )
        val words = listOf("Aa", "BB", "c", "d", "a", "b", "x")
        val inputs: Map<String, List<List<Any?>>> = mapOf(
            "hashes" to words.map { listOf(it) }, "twoHashes" to words.map { listOf(it) },
            "nullable" to (words + null).map { listOf(it) },
            "duplicateLater" to words.map { listOf(it) }, "duplicateInGroup" to words.map { listOf(it) },
            "unsigned" to listOf(0, 1, 5, 6, Int.MIN_VALUE, -1).map { listOf(it) },
        ).withDefault { listOf(emptyList()) }

        val source = header + "\n" + (shapes + forged).joinToString("\n") { it.source() }
        val oracle = source + "\n" + shapes.flatMap { s -> s.keys.indices.map { s.oracle(it) } }.joinToString("\n")
        val regular = compile(oracle, enabled = false)
        val catalog = File(dir, "mutants.tsv")
        val instrumented = compile(source, catalog)
        val mutants = MutantCatalog.read(catalog)
        val lines = source.lines()

        for (shape in shapes + forged) {
            val line = lines.indexOfFirst { it.startsWith("fun ${shape.name}(") } + 1
            // 구체 키마다 NegateEquality 하나. 쉼표로 묶였거나 되풀이된 키도 같고, 합성 OR의 변이체는 없음.
            val sites = mutants.filter { it.line == line }.sortedBy { it.column }
            assertEquals(List(shape.keys.size) { "NegateEquality" }, sites.map { it.operator }, shape.name)
            assertEquals(shape.keys.size, sites.map { it.column }.distinct().size, shape.name)
        }

        // 모든 ID를 끄거나 무관한 ID를 켜면 일반 빌드와 같고, switch가 되는 함수의 모양도 바뀌지 않음.
        for (id in listOf(NO_MUTANT, ":other#1")) {
            activeMutant = id
            for (shape in shapes + forged) {
                for (args in inputs.getValue(shape.name)) {
                    assertEquals(observe(regular, shape.name, args), observe(instrumented, shape.name, args), "${shape.name} $id $args")
                }
            }
        }
        for (shape in shapes + forged) assertEquals(hasSwitch(regular, shape.name), hasSwitch(instrumented, shape.name), shape.name)
        assertTrue(hasSwitch(regular, "hashes"))

        // 켠 ID는 그 키 하나만 `!=`로 바꾼 Kotlin과 같음. 중복 키는 앞 키가 빠지면 뒤의 같은 키 분기로 넘어감.
        for (shape in shapes) {
            val sites = mutants.filter { it.line == lines.indexOfFirst { l -> l.startsWith("fun ${shape.name}(") } + 1 }.sortedBy { it.column }
            for ((flipped, site) in sites.withIndex()) {
                activeMutant = site.id
                for (args in inputs.getValue(shape.name)) {
                    assertEquals(
                        observe(regular, "${shape.name}Flip$flipped", args), observe(instrumented, shape.name, args),
                        "${shape.name} key $flipped $args",
                    )
                }
            }
        }
        activeMutant = NO_MUTANT
        assertEquals("g0" to "Sg0", observe(instrumented, "duplicateLater", listOf("a")))
        activeMutant = mutants.filter { it.line == lines.indexOfFirst { l -> l.startsWith("fun duplicateLater(") } + 1 }.minBy { it.column }.id
        // 첫 `"a"`가 꺼지면 값 "a"는 뒤의 세 번째 분기 `g2`로 감.
        assertEquals("g2" to "Sg2", observe(instrumented, "duplicateLater", listOf("a")))
        activeMutant = NO_MUTANT

        // 널이 든 non-null String은 switch가 `hashCode()`에서 NPE를 냄. 일반 빌드가 피할 수 없는 동작이라 어떤 ID를 켜도 같음.
        // 켠 변이도 대상을 먼저 읽는 원래 순서를 지키므로 직접 편집본이 아니라 일반 빌드와 비교함.
        for (shape in forged) {
            val plain = observe(regular, shape.name, emptyList())
            assertEquals("java.lang.NullPointerException" to "", plain, shape.name)
            val line = lines.indexOfFirst { it.startsWith("fun ${shape.name}(") } + 1
            for (site in mutants.filter { it.line == line }) {
                activeMutant = site.id
                assertEquals(plain, observe(instrumented, shape.name, emptyList()), "${shape.name} ${site.id}")
            }
        }
    }

    @Test
    fun `a function of only unsigned literal keys lowers to a real switch and matches one-key edits`(@TempDir dir: File) {
        // 0, 상위 비트 하나, 최댓값: 부호 있는 Int로는 0, Int.MIN_VALUE, -1임. UInt 대상이 진짜 switch가 되는지부터 재서 봄.
        val shape = Shape("unsignedLiterals", "n: Int", "n.toUInt()", strings("0u", "0x80000000u", "UInt.MAX_VALUE"))
        val source = header + "\n" + shape.source()
        val regular = compile(source + "\n" + shape.keys.indices.joinToString("\n") { shape.oracle(it) }, enabled = false)
        val catalog = File(dir, "mutants.tsv")
        val instrumented = compile(source, catalog)
        val line = source.lines().indexOfFirst { it.startsWith("fun unsignedLiterals(") } + 1
        val sites = MutantCatalog.read(catalog).filter { it.line == line }.sortedBy { it.column }
        assertEquals(List(3) { "NegateEquality" }, sites.map { it.operator })

        assertTrue(hasSwitch(regular, shape.name))
        assertEquals(true, hasSwitch(instrumented, shape.name))
        val inputs = listOf(0, 1, 5, Int.MAX_VALUE, Int.MIN_VALUE, Int.MIN_VALUE + 1, -1).map { listOf(it) }
        for (id in listOf(NO_MUTANT, ":other#1")) {
            activeMutant = id
            for (args in inputs) assertEquals(observe(regular, shape.name, args), observe(instrumented, shape.name, args), "$id $args")
        }
        assertEquals(listOf("g0", "D", "D", "D", "g1", "D", "g2"), inputs.map { instrumented.call(shape.name, it.single()) })
        for ((flipped, site) in sites.withIndex()) {
            activeMutant = site.id
            for (args in inputs) {
                assertEquals(observe(regular, "${shape.name}Flip$flipped", args), observe(instrumented, shape.name, args), "key $flipped $args")
            }
        }
    }

    /**
     * 접히는 키가 하나뿐인 `if`·`when`은 백엔드가 switch가 아니라 비교(`if_icmpne`)로 만듦. 그래서 키 안의 `K - 1`도
     * 변이하고, 켜면 `K + 1`로 직접 고친 코드와 같아야 함. 키가 여럿인 진짜 switch의 키 안 산술은 그대로 둠.
     */
    @Test
    fun `arithmetic in a lone folded key is mutated and a real switch keeps its keys`(@TempDir dir: File) {
        val source = """
            const val K = 12
            fun ifKey(x: Int): String = if (x == K - 1) "first" else "other"
            fun subjectKey(x: Int): String = when (x) { K - 1 -> "first"; else -> "other" }
            fun switchKey(x: Int): String = when { x == K - 1 -> "first"; x == 14 -> "second"; x == 16 -> "third"; else -> "other" }
            fun subjectSwitch(x: Int): String = when (x) { K - 1 -> "first"; 14 -> "second"; 16 -> "third"; else -> "other" }
        """.trimIndent()
        val manual = source + "\n" + """
            fun ifKeyEdited(x: Int): String = if (x == K + 1) "first" else "other"
            fun subjectKeyEdited(x: Int): String = when (x) { K + 1 -> "first"; else -> "other" }
        """.trimIndent()
        val regular = compile(manual, enabled = false)
        val catalog = File(dir, "mutants.tsv")
        val instrumented = compile(source, catalog)
        val mutants = MutantCatalog.read(catalog)
        fun lineOf(name: String) = source.lines().indexOfFirst { it.startsWith("fun $name(") } + 1
        val inputs = listOf(10, 11, 12, 13, 14, 16)

        // 진짜 switch는 두 빌드 모두 그대로이고 키 안 산술의 변이체가 없음. 키가 하나면 두 빌드 모두 switch가 아님.
        for (name in listOf("switchKey", "subjectSwitch")) {
            assertTrue(hasSwitch(regular, name), name)
            assertTrue(hasSwitch(instrumented, name), name)
            assertEquals(emptyList<String>(), mutants.filter { it.line == lineOf(name) && it.operator == "ReplaceArithmetic" }.map { it.id }, name)
        }
        for (name in listOf("ifKey", "subjectKey")) {
            assertEquals(false, hasSwitch(regular, name), name)
            assertEquals(false, hasSwitch(instrumented, name), name)
        }
        for (id in listOf(NO_MUTANT, ":other#1")) {
            activeMutant = id
            for (name in listOf("ifKey", "subjectKey", "switchKey", "subjectSwitch")) {
                assertEquals(inputs.map { regular.call(name, it) }, inputs.map { instrumented.call(name, it) }, "$name $id")
            }
        }

        // 키 하나의 `K - 1`은 ReplaceArithmetic 하나를 받고, 켜면 `K + 1`로 고친 코드와 같음.
        for (name in listOf("ifKey", "subjectKey")) {
            val arithmetic = mutants.filter { it.line == lineOf(name) && it.operator == "ReplaceArithmetic" }
            assertEquals(1, arithmetic.size, name)
            activeMutant = arithmetic.single().id
            assertEquals(inputs.map { regular.call("${name}Edited", it) }, inputs.map { instrumented.call(name, it) }, name)
            assertEquals("first", instrumented.call(name, 13), name)
            assertEquals("other", instrumented.call(name, 11), name)
        }
    }

    private fun observe(loader: ClassLoader, name: String, args: List<Any?>): Pair<Any?, Any?> {
        loader.call("resetTrace")
        val result = try { loader.call(name, *args.toTypedArray()) } catch (ex: InvocationTargetException) { ex.targetException.javaClass.name }
        return result to loader.call("getTraceText")
    }

    private fun hasSwitch(loader: ClassLoader, name: String): Boolean {
        val node = ClassNode(Opcodes.ASM9)
        loader.getResourceAsStream("SourceKt.class")!!.use { ClassReader(it.readBytes()).accept(node, 0) }
        return node.methods.single { it.name == name }.instructions.any { it.opcode == Opcodes.TABLESWITCH || it.opcode == Opcodes.LOOKUPSWITCH }
    }
}
