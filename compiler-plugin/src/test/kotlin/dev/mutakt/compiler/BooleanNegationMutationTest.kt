package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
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
        // #1은 `&&`를 바꾸는 ReplaceLogical임.
        assertEquals(listOf("RemoveBooleanNegation", "ReplaceLogical") + List(3) { "RemoveBooleanNegation" },
            MutantCatalog.read(catalog).map { it.operator })
        assertEquals("Lfalse", loader.call("observe", true))
        assertEquals("LRtrue", loader.call("observe", false))
        activeMutant = "#0"
        assertEquals("LRtrue", loader.call("observe", true))
        assertEquals("Lfalse", loader.call("observe", false))
        for (id in listOf("#2", "#3")) {
            activeMutant = id
            assertEquals(false, loader.call("nested", true))
        }
        activeMutant = "#4"
        assertEquals(true, loader.call("explicitCall", true))
    }

    @Test
    fun `nullable and platform operands retain unboxing failures`() {
        val loader = compile("""
            import dev.mutakt.compiler.JavaBooleans
            fun nullable(value: Boolean?) = !value!!
            fun platform(): Any = try { !JavaBooleans.missing() } catch (e: NullPointerException) { "NPE" }
            fun nullValue(): Any = try { nullable(null) } catch (e: NullPointerException) { "NPE" }
        """)
        assertEquals("NPE", loader.call("platform"))
        assertEquals("NPE", loader.call("nullValue"))
        activeMutant = "#0"
        assertEquals(true, loader.call("nullable", true))
        assertEquals("NPE", loader.call("nullValue"))
        activeMutant = "#1"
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
        assertEquals(List(2) { "NegateEquality" }, MutantCatalog.read(catalog).map { it.operator })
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
