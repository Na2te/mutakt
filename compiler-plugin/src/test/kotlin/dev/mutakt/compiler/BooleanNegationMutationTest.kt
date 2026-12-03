package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class BooleanNegationMutationTest {
    @TempDir lateinit var temp: File
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    @Test
    fun `explicit negations are removed with once only evaluation and short circuiting`() {
        val catalog = File(temp, "mutants.tsv")
        val loader = compile("""
            val log = StringBuilder()
            fun left(value: Boolean): Boolean { log.append("L"); return value }
            fun right(): Boolean { log.append("R"); return true }
            fun observe(value: Boolean): String { log.clear(); val result = !left(value) && right(); return log.toString() + result }
            fun nested(value: Boolean) = !!value
            fun explicitCall(value: Boolean) = value.not()
        """, catalog)
        val mutants = MutantCatalog.read(catalog)
        // `left`·`right`의 반환, `observe`의 `!`와 `&&`, `nested`의 `!` 둘과 반환, `explicitCall`의 `.not()`과 반환 순서임.
        // `right`는 `true`를 돌려줘 FalseReturn만 받음. `observe`는 String을 돌려줘 반환값 변이체가 없음.
        assertEquals(
            listOf("TrueReturn", "FalseReturn", "FalseReturn", "RemoveBooleanNegation", "ReplaceLogical",
                "RemoveBooleanNegation", "RemoveBooleanNegation", "TrueReturn", "FalseReturn",
                "RemoveBooleanNegation", "TrueReturn", "FalseReturn"),
            mutants.map { it.operator },
        )
        val (observe, nestedOuter, nestedInner, explicitCall) = mutants.filter { it.operator == "RemoveBooleanNegation" }.map { it.id }
        assertEquals("Lfalse", loader.call("observe", true))
        assertEquals("LRtrue", loader.call("observe", false))
        activeMutant = observe
        assertEquals("LRtrue", loader.call("observe", true))
        assertEquals("Lfalse", loader.call("observe", false))
        for (id in listOf(nestedOuter, nestedInner)) {
            activeMutant = id
            assertEquals(false, loader.call("nested", true))
        }
        activeMutant = explicitCall
        assertEquals(true, loader.call("explicitCall", true))
    }

    @Test
    fun explicitTypeCheckNegationsPreserveTheHandEditedOverloadOrRecordTheSkippedSite() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            fun guarded(x: Any?): Boolean { if (!(x is String)) return false; return enabled(x) }
            fun method(x: Any?): Boolean { if ((x is String).not()) return false; return enabled(x) }
            fun needsLength(x: Any?): Int { if (!(x is String)) return -1; return x.length }
            fun stable(x: Any?): Boolean { if (!(x is String)) return true; return enabled(x as Any?) }
            fun plain(flag: Boolean) = !flag
            fun independent(x: Any?): Boolean { val result = !(x is String); return if (x is String) result && enabled(x) else result }
        """.trimIndent()
        val lines = source.lines()
        fun position(function: String, token: String): Pair<Int, Int> {
            val (line, text) = lines.withIndex().single { it.value.startsWith("fun " + function + "(") }
            return line + 1 to text.indexOf(token) + 1
        }
        val catalog = File(temp, "mutants.tsv")
        val ordinary = compile(source, enabled = false)
        val instrumented = compile(source, catalog)
        fun edited(line: String) = line.replace("!(x is String)", "(x is String)")
            .replace("(x is String).not()", "(x is String)").replace("!flag", "flag")
        val manual = compile(lines.joinToString("\n") { if (it.startsWith("fun needsLength(")) it else edited(it) }, enabled = false)
        val incomplete = assertThrows(IllegalStateException::class.java) {
            compile(edited(lines.single { it.startsWith("fun needsLength(") }), enabled = false)
        }
        assertTrue(incomplete.message.orEmpty().contains("unresolved reference 'length'", ignoreCase = true), incomplete.message)
        val values = listOf(42, null, "x")
        for (name in listOf("guarded", "method")) {
            assertEquals(listOf(false, false, true), values.map { ordinary.outcome(name, it) })
            assertEquals(values.map { ordinary.outcome(name, it) }, values.map { instrumented.outcome(name, it) })
            assertEquals(listOf(false, false, false), values.map { manual.outcome(name, it) })
        }
        val negations = MutantCatalog.read(catalog).filter { it.operator == "RemoveBooleanNegation" }
        val allowed = listOf("stable", "plain", "independent")
        assertEquals(allowed.map { position(it, "!") }, negations.map { it.line to it.column })
        for ((name, mutant) in allowed.zip(negations)) {
            val inputs = if (name == "plain") listOf(false, true) else values
            activeMutant = NO_MUTANT
            assertEquals(inputs.map { ordinary.outcome(name, it) }, inputs.map { instrumented.outcome(name, it) })
            activeMutant = mutant.id
            assertEquals(inputs.map { manual.outcome(name, it) }, inputs.map { instrumented.outcome(name, it) })
        }
        val scope = File(temp, SCOPE_FILE_NAME).readLines().map { it.split('\t') }
            .filter { it[0] == "smart_cast_skipped" && it[3] == "RemoveBooleanNegation" }
        val excluded = listOf(position("guarded", "!"), position("method", "not"), position("needsLength", "!"))
        assertEquals(excluded, scope.map { it[2].toInt() to it[4].substringAfter("column=").toInt() }.sortedBy { it.first })
    }

    @Test
    fun `nullable and platform operands retain unboxing failures`() {
        val catalog = File(temp, "nullable.tsv")
        val loader = compile("""
            import dev.mutakt.compiler.JavaBooleans
            fun nullable(value: Boolean?) = !value!!
            fun platform(): Any = try { !JavaBooleans.missing() } catch (e: NullPointerException) { "NPE" }
            fun nullValue(): Any = try { nullable(null) } catch (e: NullPointerException) { "NPE" }
        """, catalog)
        // `nullable`의 `!`와 그 Boolean 반환, `platform`의 `!`. `platform`·`nullValue`는 Any를 돌려줌.
        val mutants = MutantCatalog.read(catalog)
        assertEquals(listOf("RemoveBooleanNegation", "TrueReturn", "FalseReturn", "RemoveBooleanNegation"), mutants.map { it.operator })
        assertEquals("NPE", loader.call("platform"))
        assertEquals("NPE", loader.call("nullValue"))
        activeMutant = mutants[0].id
        assertEquals(true, loader.call("nullable", true))
        assertEquals("NPE", loader.call("nullValue"))
        for (returned in mutants.subList(1, 3)) {
            activeMutant = returned.id
            assertEquals("NPE", loader.call("nullValue"))
        }
        activeMutant = mutants[3].id
        assertEquals("NPE", loader.call("platform"))
    }

    @Test
    fun `generated negations and custom operators are excluded`() {
        val catalog = File(temp, "excluded.tsv")
        val source = """
            class Custom { operator fun not() = true }
            fun custom(value: Custom) = !value
            fun unequal(a: Int, b: Int) = a != b
            fun notIn(a: Int, values: List<Int>) = a !in values
            fun notType(a: Any?) = a !is String
            fun safe(a: String?) = a?.length ?: 0
            fun safeChain(a: List<String>?) = a?.firstOrNull()?.length
            fun elvisReturn(a: Boolean?): Boolean { val value = a ?: return false; return value }
            fun safeBoolean(a: Boolean?) = a?.let { it } ?: false
            fun loop(xs: List<Int>): Int { for (x in xs) { if (x == 0) break }; return 0 }
            fun whileLoop(xs: Iterator<Int>): Int { while (xs.hasNext()) xs.next(); return 0 }
            data class Data(val value: Boolean)
        """
        val regular = compile(source, enabled = false)
        val instrumented = compile(source, catalog)
        // 부정 변이체는 하나도 없고 사용자가 쓴 `!=`·`==`만 NegateEquality를 받음. 나머지는 함수 반환값 변이체로,
        // `Custom.not`(`true`라 FalseReturn만), `custom`, `unequal`, `notIn`, `notType`, `safe`(Int), `safeChain`(Int?),
        // `elvisReturn`의 `return false`(TrueReturn만)와 `return value`, `safeBoolean` 순서임. `loop`·`whileLoop`는
        // 상수 0을 돌려줘 ZeroReturn이 없음.
        assertEquals(
            listOf("FalseReturn", "TrueReturn", "FalseReturn", "NegateEquality", "TrueReturn", "FalseReturn",
                "TrueReturn", "FalseReturn", "TrueReturn", "FalseReturn", "ZeroReturn", "NullReturn", "TrueReturn",
                "TrueReturn", "FalseReturn", "TrueReturn", "FalseReturn", "NegateEquality"),
            MutantCatalog.read(catalog).map { it.operator },
        )
        fun same(name: String, vararg args: Any?) = assertEquals(regular.call(name, *args), instrumented.call(name, *args), name)
        same("unequal", 1, 2)
        same("notIn", 3, listOf(1, 2))
        same("notType", null)
        same("safe", null)
        same("safe", "text")
        same("safeChain", null)
        same("elvisReturn", null)
        same("safeBoolean", null)
        same("safeBoolean", true)
        same("loop", listOf(1, 0, 2))
        assertEquals(regular.call("whileLoop", listOf(1, 2).iterator()), instrumented.call("whileLoop", listOf(1, 2).iterator()))
    }

    @Test
    fun `enum when negations preserve regular null subject behavior`() {
        val source = """
            enum class E { A, B }
            @Suppress("UNCHECKED_CAST") fun <T> nul(): T = null as T
            private val ready = true
            fun classify(): Any = try { when (nul<E>()) { E.A -> 1; else if !ready -> 2; else -> 3 } } catch (e: NullPointerException) { "NPE" }
            fun constant(): Any = try { when (nul<E>()) { E.A -> 1; else if !true -> 2; else -> 3 } } catch (e: NullPointerException) { "NPE" }
        """
        val regular = compile(source, enabled = false)
        val mutated = compile(source)
        assertEquals(3, regular.call("classify"))
        assertEquals(regular.call("classify"), mutated.call("classify"))
        assertEquals(regular.call("constant"), mutated.call("constant"))
    }
}
