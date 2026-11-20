package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class UnitCallMutationTest {
    @TempDir lateinit var temp: File
    @AfterEach fun reset() { activeMutant = NO_MUTANT; JavaUnitCalls.log.setLength(0) }

    @Test
    fun `user Unit calls preserve receiver and argument order while omitting invocation`() {
        val catalog = File(temp, "mutants.tsv")
        val loader = compile("""
            val log = StringBuilder()
            class Receiver { fun send(a: Int, b: Int) { log.append("S") } }
            fun receiver(): Receiver { log.append("R"); return Receiver() }
            fun first(): Int { log.append("A"); return 1 }
            fun second(): Int { log.append("B"); return 2 }
            fun observe(): String { log.clear(); receiver().send(first(), second()); return log.toString() }
            fun fail(): Int { log.append("F"); throw IllegalStateException("argument") }
            fun throwing(): String { log.clear(); try { receiver().send(fail(), second()) } catch (e: IllegalStateException) {}; return log.toString() }
            fun named(): String { log.clear(); receiver().send(b = second(), a = first()); return log.toString() }
        """, catalog)
        // `first`·`second`가 돌려주는 Int의 반환값 변이체 뒤에 `send` 호출 셋. `receiver`는 Receiver를 돌려줘 받지 않음.
        val mutants = MutantCatalog.read(catalog)
        assertEquals(List(2) { "ZeroReturn" } + List(3) { "RemoveUnitCall" }, mutants.map { it.operator })
        val (observe, throwing, named) = mutants.drop(2).map { it.id }
        assertEquals("RABS", loader.call("observe"))
        assertEquals("RF", loader.call("throwing"))
        assertEquals("RBAS", loader.call("named"))
        activeMutant = observe
        assertEquals("RAB", loader.call("observe"))
        activeMutant = throwing
        assertEquals("RF", loader.call("throwing"))
        activeMutant = named
        assertEquals("RBA", loader.call("named"))
    }

    @Test
    fun `ordinary functions named invoke can be removed while operator and function values keep their calls`() {
        val source = """
            val trace = StringBuilder()
            fun arg(): String { trace.append("A"); return "x" }
            class Sink { fun invoke(value: String) { trace.append("M") } }
            class Functor { operator fun invoke(value: String) { trace.append("O") } }
            fun invoke(value: String) { trace.append("T") }
            fun String.invoke(value: String) { trace.append("E") }
            fun recv(): Sink { trace.append("R"); return Sink() }
            fun observe(): String {
                trace.clear()
                invoke(arg())
                recv().invoke(arg())
                "r".invoke(arg())
                val f = Functor()
                f("implicit")
                f.invoke("explicit")
                val block: (String) -> Unit = { trace.append("F"); Unit }
                block("implicit")
                block.invoke("explicit")
                return trace.toString()
            }
        """.trimIndent()
        val catalog = File(temp, "invoke.tsv")
        val loader = compile(source, catalog)
        val calls = MutantCatalog.read(catalog)
        assertEquals(listOf(10, 11, 12), calls.map { it.line })
        assertEquals(setOf("RemoveUnitCall"), calls.map { it.operator }.toSet())
        assertEquals("ATRAMAEOOFF", loader.call("observe"))
        for ((mutant, omitted) in calls.zip("TME".toList())) {
            activeMutant = mutant.id
            assertEquals("ATRAMAEOOFF".replace(omitted.toString(), ""), loader.call("observe"))
        }
    }

    @Test
    fun `external Java void calls can be removed and argument exceptions still happen`() {
        val catalog = File(temp, "mutants.tsv")
        val loader = compile("""
            import dev.mutakt.compiler.JavaUnitCalls
            fun execute(value: Int) { JavaUnitCalls.record(value) }
            fun fail(): Int = throw IllegalStateException("argument")
            fun throwing(): String = try { JavaUnitCalls.record(fail()); "missed" } catch (e: IllegalStateException) { e.message!! }
            fun value(value: Int) = value.toString()
        """, catalog)
        assertEquals(List(2) { "RemoveUnitCall" }, MutantCatalog.read(catalog).map { it.operator })
        loader.call("execute", 7)
        assertEquals("7", JavaUnitCalls.log.toString())
        JavaUnitCalls.log.setLength(0)
        activeMutant = "#0"
        loader.call("execute", 7)
        assertEquals("", JavaUnitCalls.log.toString())
        activeMutant = "#1"
        assertEquals("argument", loader.call("throwing"))
    }

    @Test
    fun `inline suspend generic accessor function value and omitted default calls are excluded`() {
        val catalog = File(temp, "excluded.tsv")
        val source = """
            inline fun inlined(block: () -> Unit) = block()
            suspend fun suspended() {}
            fun defaults(a: Int = 1) {}
            fun <T> generic(value: T) {}
            var property = 0
            fun nullableUnit(): Unit? = null
            fun discardedValues() { nullableUnit(); 1.toString() }
            fun observe(block: () -> Unit) { inlined {}; defaults(); generic(1); block(); property = 1; println("ok") }
            suspend fun coroutine() { suspended() }
            data class Data(val a: Int)
        """
        compile(source, catalog)
        assertEquals(emptyList<Mutant>(), MutantCatalog.read(catalog))
    }
}
