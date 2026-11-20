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
 * 호출 결과 키(`pick()`)와 enum 리터럴을 섞은 `when`의 비교가 예산 때문에 일부만 계측될 때도 원래 동작을 지키는지 봄.
 *
 * 선언상 non-null인 enum에 제네릭으로 실제 null을 넘김. 일반 빌드는 `pick()`을 한 번 평가한 뒤 `"other"`를 돌려주므로, 키 하나만
 * 계측해 `ordinal()`을 먼저 읽으면 모든 ID를 꺼도 NPE가 남.
 */
class PartialEnumWhenTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    private val header = """
        enum class E { A, B, C }
        const val DEBUG = true
        var sink = 0
        val trace = StringBuilder()
        @Suppress("mutakt", "UNCHECKED_CAST") fun <T> hole(): T = null as T
        @Suppress("mutakt", "UNCHECKED_CAST") fun <T> subject(n: Int): T = listOf(null, E.A, E.B, E.C)[n] as T
        @Suppress("mutakt") fun pick(): E { trace.append("P"); return E.B }
        @Suppress("mutakt") fun resetTrace() { trace.clear() }
        @Suppress("mutakt") fun getTraceText() = trace.toString()
    """.trimIndent()

    @Test
    fun `partially instrumented dynamic and enum keys preserve evaluation order at the point budget`(@TempDir dir: File) {
        // Each preceding `if` is one point. 498 leaves room for both keys, 499 for one (the first in source order), 500 for none.
        val sizes = listOf(498, 499, 500)
        val functions = listOf(false, true).flatMap { enumFirst -> sizes.map { Triple(prefix(enumFirst) + it, it, enumFirst) } }
        val source = header + "\n" + functions.joinToString("\n") { (name, before, enumFirst) -> function(name, before, enumFirst) }
        // The oracle edits one key of the same `when`, written as a subjectless chain the way a user would.
        val oracle = source + "\n" + listOf(false, true).flatMap { enumFirst ->
            (0..1).map { flipped -> oracle(prefix(enumFirst) + "Flip$flipped", enumFirst, flipped) }
        }.joinToString("\n")
        val regular = compile(oracle, enabled = false)
        val catalog = File(dir, "mutants.tsv")
        val instrumented = compile(source, catalog)
        val mutants = MutantCatalog.read(catalog)

        for ((name, before, enumFirst) in functions) {
            val start = source.lines().indexOfFirst { it.startsWith("fun $name(") } + 1
            val keys = mutants.filter { it.line in start + before + 2..start + before + 3 }
            assertTrue(keys.all { it.operator == "NegateEquality" }, "$name: ${keys.map { it.operator }}")
            // 499 keeps one key: the plugin then states the original sequential dispatch explicitly, so no ordinal read is lost.
            assertEquals(500 - before, keys.size, name)
            if (!enumFirst) assertEquals("other" to "P", observe(regular, name), name)

            for (id in listOf(NO_MUTANT, ":other#1")) {
                activeMutant = id
                for (n in 0..3) assertEquals(observe(regular, name, n), observe(instrumented, name, n), "$name with $id and input $n")
            }
            for (key in keys) {
                activeMutant = key.id
                val flipped = key.line - (start + before + 2)
                for (n in 0..3) {
                    assertEquals(observe(regular, "${prefix(enumFirst)}Flip$flipped", n), observe(instrumented, name, n), "$name key $flipped input $n")
                }
            }
        }
    }

    @Test
    fun `a key after a constant true else-if is not gated while the dynamic key before it is`(@TempDir dir: File) {
        val source = header + "\n" + """
            fun gated(n: Int): String = when (hole<E>()) {
                pick() -> "dynamic"
                else if DEBUG -> "debug"
                E.A -> "one"
                else -> "other"
            }
        """.trimIndent()
        val oracle = source + "\n" +
            "fun gatedFlip(n: Int): String { val s = hole<E>(); " +
            "return when { s != pick() -> \"dynamic\"; DEBUG -> \"debug\"; s == E.A -> \"one\"; else -> \"other\" } }"
        val regular = compile(oracle, enabled = false)
        val catalog = File(dir, "mutants.tsv")
        val instrumented = compile(source, catalog)
        val mutants = MutantCatalog.read(catalog)

        val start = source.lines().indexOfFirst { it.startsWith("fun gated(") } + 1
        val pickLine = start + 1
        val enumLine = start + 3
        val inWhen = mutants.filter { it.line in start..start + 5 }
        assertEquals(listOf(pickLine to "NegateEquality"), inWhen.map { it.line to it.operator })
        val eliminated = File(dir, SCOPE_FILE_NAME).readLines().drop(1).map { it.split('\t') }.filter { it[0] == "eliminated" }
        assertEquals(listOf(enumLine to "NegateEquality"), eliminated.map { it[2].toInt() to it[4].substringBefore(';') })

        for (id in listOf(NO_MUTANT, ":other#1")) {
            activeMutant = id
            assertEquals("debug" to "P", observe(instrumented, "gated"), id)
            assertEquals(observe(regular, "gated"), observe(instrumented, "gated"), id)
        }
        activeMutant = inWhen.single().id
        assertEquals("dynamic" to "P", observe(instrumented, "gated"))
        assertEquals(observe(regular, "gatedFlip"), observe(instrumented, "gated"))
    }

    private fun prefix(enumFirst: Boolean) = if (enumFirst) "enumFirst" else "dynamicFirst"

    /** [before] points ahead of one `when`, with the dynamic and enum keys in the order given. */
    private fun function(name: String, before: Int, enumFirst: Boolean): String {
        val keys = if (enumFirst) listOf("E.A -> \"one\"", "pick() -> \"dynamic\"") else listOf("pick() -> \"dynamic\"", "E.A -> \"one\"")
        return "fun $name(n: Int): String {\n" +
            (0 until before).joinToString("") { "if (n > $it) sink++\n" } +
            "return when (subject<E>(n)) {\n${keys[0]}\n${keys[1]}\nelse -> \"other\"\n}\n}"
    }

    private fun oracle(name: String, enumFirst: Boolean, flipped: Int): String {
        val keys = if (enumFirst) listOf("E.A" to "one", "pick()" to "dynamic") else listOf("pick()" to "dynamic", "E.A" to "one")
        val branches = keys.mapIndexed { i, (key, result) -> "${if (i == flipped) "s != $key" else "s == $key"} -> \"$result\"" }
        return "fun $name(n: Int): String { val s = subject<E>(n); return when { ${branches.joinToString("; ")}; else -> \"other\" } }"
    }

    /** 결과(또는 예외 클래스 이름)와 `pick()`이 남긴 흔적. */
    private fun observe(loader: ClassLoader, name: String, input: Int = 0): Pair<Any?, Any?> {
        loader.call("resetTrace")
        val result = try { loader.call(name, input) } catch (ex: InvocationTargetException) { ex.targetException.javaClass.name }
        return result to loader.call("getTraceText")
    }
}
