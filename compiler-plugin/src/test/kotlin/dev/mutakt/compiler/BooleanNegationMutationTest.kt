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

    private fun String.position(function: String, token: String): Pair<Int, Int> {
        val (line, text) = lines().withIndex().single { it.value.startsWith("fun $function(") }
        val offset = text.indexOf(token)
        require(offset >= 0) { "$token in $text" }
        return line + 1 to offset + 1
    }

    private fun skippedPositions(operator: String): List<Pair<Int, Int>> =
        File(temp, SCOPE_FILE_NAME).readLines().map { it.split('\t') }
            .filter { it[0] == "smart_cast_skipped" && it[3] == operator }
            .map { it[2].toInt() to it[4].substringAfter("column=").toInt() }
            .sortedBy { it.first }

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
        assertEquals(allowed.map { source.position(it, "!") }, negations.map { it.line to it.column })
        for ((name, mutant) in allowed.zip(negations)) {
            val inputs = if (name == "plain") listOf(false, true) else values
            activeMutant = NO_MUTANT
            assertEquals(inputs.map { ordinary.outcome(name, it) }, inputs.map { instrumented.outcome(name, it) })
            activeMutant = mutant.id
            assertEquals(inputs.map { manual.outcome(name, it) }, inputs.map { instrumented.outcome(name, it) })
        }
        val excluded = listOf(source.position("guarded", "!"), source.position("method", "not"), source.position("needsLength", "!"))
        assertEquals(excluded, skippedPositions("RemoveBooleanNegation"))
    }

    @Test
    fun booleanPropertyAndContractlessPredicateKeepTheirNegationsWhileAContractAliasIsSkipped() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            import kotlin.contracts.*
            sealed interface Entry
            class Field(val visible: Boolean): Entry
            class Text(val value: String): Entry
            fun getter(i: Int): Boolean { var e: Entry = if (i == 0) Field(false) else Text("x"); if (i < 0) e = Field(true); return when (e) { is Field -> !e.visible; is Text -> e.value.isNotEmpty() } }
            fun present(x: Any?): Boolean = x != null
            fun predicate(input: Any?): Boolean { var x = input; if (x === Unit) x = null; val answer = !present(x); return if (x is String) answer && x.length > 0 else answer }
            @OptIn(ExperimentalContracts::class) fun isText(x: Any?): Boolean { contract { returns(true) implies (x is String) }; return x is String }
            fun alias(x: Any?): Boolean { val check = isText(x); if (!check) return false; return enabled(x) }
        """.trimIndent()
        val catalog = File(temp, "operators.tsv")
        val plain = compile(source, enabled = false)
        val instrumented = compile(source, catalog)
        val hand = compile(source.replace("!e.visible", "e.visible").replace("!present", "present").replace("!check", "check"), enabled = false)
        val mutants = MutantCatalog.read(catalog).filter { it.operator == "RemoveBooleanNegation" }
        assertEquals(listOf(source.position("getter", "!"), source.position("predicate", "!")), mutants.map { it.line to it.column })
        assertEquals(listOf(source.position("alias", "!")), skippedPositions("RemoveBooleanNegation"))
        val inputs = listOf(42, null, "x")
        assertEquals(listOf(false, false, true), inputs.map { plain.outcome("alias", it) })
        assertEquals(inputs.map { plain.outcome("alias", it) }, inputs.map { instrumented.outcome("alias", it) })
        assertEquals(listOf(false, false, false), inputs.map { hand.outcome("alias", it) })
        for ((index, example) in listOf("getter" to listOf(-1, 0, 1), "predicate" to inputs).withIndex()) {
            val (name, values) = example
            activeMutant = NO_MUTANT
            val original = values.map { plain.outcome(name, it) }
            assertEquals(original, values.map { instrumented.outcome(name, it) }, name)
            activeMutant = mutants[index].id
            val edited = values.map { hand.outcome(name, it) }
            assertTrue(edited != original, name)
            assertEquals(edited, values.map { instrumented.outcome(name, it) }, name)
        }
    }

    @Test
    fun booleanLiteralEqualityAndInequalityFollowTheHandEditedOverloadInBothOperandOrders() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            fun rightFalse(x: Any?): Boolean { if ((x is String) == false) return false; return enabled(x) }
            fun leftTrue(x: Any?): Boolean { if (true == (x is String)) return enabled(x); return false }
            fun rightTrue(x: Any?): Boolean { if ((x is String) != true) return false; return enabled(x) }
            fun leftFalse(x: Any?): Boolean { if (false != (x is String)) return enabled(x); return false }
            fun needsLength(x: Any?): Int { if ((x is String) == false) return -1; return x.length }
            fun stable(x: Any?): Boolean { if ((x is String) == false) return true; return enabled(x as Any?) }
            fun checkbox(flag: Boolean): Boolean = true == flag
            fun independent(x: Any?): Boolean { val answer = (x is String) == false; return if (x is String) answer && enabled(x) else answer }
        """.trimIndent()
        val catalog = File(temp, "operators.tsv")
        val ordinary = compile(source, enabled = false)
        val instrumented = compile(source, catalog)
        // Each function is independent and contains just one equality. Keep needsLength compilable
        // in the combined hand-edited project; compile its rejected source edit separately.
        fun swap(line: String) = if ("==" in line) line.replace("==", "!=") else line.replace("!=", "==")
        val manual = compile(source.lines().joinToString("\n") { if (it.startsWith("fun needsLength(")) it else swap(it) }, enabled = false)
        val failure = assertThrows(IllegalStateException::class.java) {
            compile(swap(source.lines().single { it.startsWith("fun needsLength(") }), enabled = false)
        }
        assertTrue(failure.message.orEmpty().contains("unresolved reference 'length'", ignoreCase = true), failure.message)
        val inputs = listOf(42, null, "x")
        val unsafe = listOf("rightFalse" to "==", "leftTrue" to "==", "rightTrue" to "!=", "leftFalse" to "!=", "needsLength" to "==")
        for ((name, _) in unsafe.dropLast(1)) {
            assertEquals(listOf(false, false, true), inputs.map { ordinary.outcome(name, it) }, name)
            assertEquals(inputs.map { ordinary.outcome(name, it) }, inputs.map { instrumented.outcome(name, it) }, name)
            assertEquals(listOf(false, false, false), inputs.map { manual.outcome(name, it) }, name)
        }
        val safe = listOf("stable", "checkbox", "independent")
        val mutants = MutantCatalog.read(catalog).filter { it.operator == "NegateEquality" }
        assertEquals(safe.map { source.position(it, "==") }, mutants.map { it.line to it.column })
        assertEquals(unsafe.map { (name, token) -> source.position(name, token) }, skippedPositions("NegateEquality"))
        for ((name, mutant) in safe.zip(mutants)) {
            val values = if (name == "checkbox") listOf(false, true) else inputs
            activeMutant = NO_MUTANT
            val original = values.map { ordinary.outcome(name, it) }
            assertEquals(original, values.map { instrumented.outcome(name, it) }, name)
            activeMutant = mutant.id
            val changed = values.map { manual.outcome(name, it) }
            assertTrue(original != changed, name)
            assertEquals(changed, values.map { instrumented.outcome(name, it) }, name)
        }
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
