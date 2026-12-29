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
    fun aGenericResultSubstitutedWithUnitIsNotAnOrdinaryUnitCall() {
        val catalog = File(temp, "generic-result.tsv")
        val loader = compile("""
            val log = StringBuilder()
            class Outer<T>(val value: T) {
                inner class Inner {
                    fun read(): T { log.append("read"); return value }
                    fun write() { log.append("write") }
                }
            }
            fun observe(): String {
                log.clear()
                val inner = Outer(Unit).Inner()
                inner.read()
                inner.write()
                return log.toString()
            }
        """.trimIndent(), catalog)
        val removed = MutantCatalog.read(catalog).filter { it.operator == "RemoveUnitCall" }
        assertEquals(listOf(12), removed.map { it.line })
        assertEquals("readwrite", loader.call("observe"))
        activeMutant = removed.single().id
        assertEquals("read", loader.call("observe"))
    }

    @Test
    fun `callable references keep their receivers and only explicit calls can be removed`() {
        val catalog = File(temp, "references.tsv")
        val loader = compile("""
            val trace = StringBuilder()
            fun send(x: String) { trace.append(x) }
            class Sink { fun write(x: String) { trace.append(x) } }
            fun sink(flag: Boolean): Sink { trace.append(flag); return Sink() }
            fun observe(flag: Boolean): String {
                trace.clear()
                listOf("A").forEach(::send)
                "B".let(sink(!flag)::write)
                listOf("C").forEach { send(it) }
                send("D")
                return trace.toString()
            }
        """.trimIndent(), catalog)
        val mutants = MutantCatalog.read(catalog)
        assertEquals(
            listOf(8 to "RemoveBooleanNegation", 9 to "RemoveUnitCall", 10 to "RemoveUnitCall"),
            mutants.map { it.line to it.operator },
        )
        assertEquals("AtrueBCD", loader.call("observe", false))
        for ((mutant, expected) in mutants.zip(listOf("AfalseBCD", "AtrueBD", "AtrueBC"))) {
            activeMutant = mutant.id
            assertEquals(expected, loader.call("observe", false))
        }
    }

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
    fun `signature polymorphic writes keep their argument types and evaluate operands when removed`() {
        val source = """
            import java.lang.invoke.MethodHandles
            import java.lang.invoke.VarHandle

            class Slot { @JvmField @Volatile var number: Int = 0 }
            val trace = StringBuilder()
            val handle = MethodHandles.lookup().findVarHandle(Slot::class.java, "number", Int::class.javaPrimitiveType)
                .withInvokeExactBehavior()
            fun receiver(): VarHandle { trace.append("R"); return handle }
            fun target(slot: Slot): Slot { trace.append("T"); return slot }
            fun value(fail: Boolean): Int { trace.append("V"); if (fail) error("value"); return 9 }
            fun write(fail: Boolean): String {
                trace.clear()
                val slot = Slot()
                try { receiver().set(target(slot), value(fail)) }
                catch (e: IllegalStateException) { trace.append("!") }
                return "${'$'}trace:${'$'}{slot.number}"
            }
            val elements = MethodHandles.arrayElementVarHandle(Array<String>::class.java).withInvokeExactBehavior()
            fun writeArray(value: String?): String? {
                val array = arrayOf<String?>("before")
                elements.setRelease(array, 0, value)
                return array[0]
            }
        """.trimIndent()
        fun outcomes(loader: ClassLoader) = listOf(
            loader.call("write", false), loader.call("write", true),
            loader.call("writeArray", "after"), loader.call("writeArray", null),
        )

        val ordinary = outcomes(compile(source, enabled = false))
        assertEquals(listOf("RTV:9", "RTV!:0", "after", null), ordinary)
        val catalog = File(temp, "varhandle.tsv")
        val instrumented = compile(source, catalog)
        assertEquals(ordinary, outcomes(instrumented))
        val writes = MutantCatalog.read(catalog).filter { it.operator == "RemoveUnitCall" }
        assertEquals(2, writes.size)
        activeMutant = writes[0].id
        assertEquals(listOf("RTV:0", "RTV!:0", "after", null), outcomes(instrumented))
        activeMutant = writes[1].id
        assertEquals(listOf("RTV:9", "RTV!:0", "before", "before"), outcomes(instrumented))
    }

    /** 함수 [name]을 부르고 기록과 함께 결과를 돌려줌. 예외는 종류와 메시지로 적음. */
    private fun observe(loader: ClassLoader, name: String, vararg args: Any?): String {
        val result = runCatching { loader.call(name, *args) }.fold({ "=$it" }, {
            val error = (it as java.lang.reflect.InvocationTargetException).targetException
            "!${error.javaClass.simpleName}"
        })
        val trace = loader.loadClass("SourceKt").getMethod("getTrace").invoke(null)
        return "$trace$result"
    }

    @Test
    fun `a null Java receiver fails at the call after its arguments, as in Kotlin`() {
        val source = """
            import dev.mutakt.compiler.JavaReceivers
            val trace = StringBuilder()
            fun arg(t: String): String { trace.append("[arg${'$'}t]"); return t }
            fun send(missing: Boolean) { trace.clear(); JavaReceivers.make(missing).runWith(arg("A")) }
        """.trimIndent()
        val regular = compile(source, enabled = false)
        val catalog = File(temp, "receiver.tsv")
        val loader = compile(source, catalog)
        val call = MutantCatalog.read(catalog).single { it.operator == "RemoveUnitCall" }
        val plain = listOf(true, false).map { observe(regular, "send", it) }
        assertEquals(listOf("[argA]!NullPointerException", "[argA]=null"), plain)
        for (id in listOf(NO_MUTANT, "#999")) {
            activeMutant = id
            assertEquals(plain, listOf(true, false).map { observe(loader, "send", it) }, id)
        }
        // 호출만 뺀 소스처럼 받는 쪽과 인자는 계산하고 NPE는 내지 않음.
        activeMutant = call.id
        assertEquals(listOf("[argA]=null", "[argA]=null"), listOf(true, false).map { observe(loader, "send", it) })
    }

    /** 같은 클래스를 새로 읽는 클래스로더. `object`의 초기화를 처음부터 다시 봄. */
    private fun fresh(loader: ClassLoader) = (loader as java.net.URLClassLoader).let { java.net.URLClassLoader(it.urLs, it.parent) }

    @Test
    fun `an object is initialized where Kotlin initializes it`() {
        val source = """
            val trace = StringBuilder()
            fun arg(t: String): String { trace.append("[arg${'$'}t]"); return t }
            object Registry { init { trace.append("[init]") }; @JvmStatic fun add(s: String) { trace.append("[add${'$'}s]") } }
            object Members { init { trace.append("[members]") }; fun add(s: String) { trace.append("[member${'$'}s]") } }
            class Host { companion object { init { trace.append("[host]") }; @JvmStatic fun add(s: String) { trace.append("[host${'$'}s]") } } }
            fun register() { Registry.add(arg("B")); Members.add(arg("C")); Host.add(arg("D")) }
        """.trimIndent()
        val regular = compile(source, enabled = false)
        val catalog = File(temp, "object.tsv")
        val loader = compile(source, catalog)
        val plain = observe(fresh(regular), "register")
        assertEquals("[argB][init][addB][members][argC][memberC][host][argD][hostD]=null", plain)
        for (id in listOf(NO_MUTANT, "#999")) {
            activeMutant = id
            assertEquals(plain, observe(fresh(loader), "register"), id)
        }
        val (static, member, companion) = MutantCatalog.read(catalog).filter { it.operator == "RemoveUnitCall" }.map { it.id }
        activeMutant = static
        assertEquals("[argB][members][argC][memberC][host][argD][hostD]=null", observe(fresh(loader), "register"))
        activeMutant = member
        assertEquals("[argB][init][addB][members][argC][host][argD][hostD]=null", observe(fresh(loader), "register"))
        activeMutant = companion
        assertEquals("[argB][init][addB][members][argC][memberC][host][argD]=null", observe(fresh(loader), "register"))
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

    @Test
    fun onlyTheUserCallCanBeRemovedWhenItDelegatesToTheStandardLibrary() {
        val catalog = File(temp, "sort.tsv")
        val loader = compile("""
            fun arrange(values: IntArray) { values.sort() }
            fun runSort(values: IntArray) { arrange(values) }
        """.trimIndent(), catalog)

        val site = MutantCatalog.read(catalog).single()
        assertEquals("RemoveUnitCall", site.operator)
        assertEquals(2, site.line)
        fun sortedBy(name: String) = intArrayOf(2, 1).also { loader.call(name, it) }.toList()
        assertEquals(listOf(1, 2), sortedBy("runSort"))
        activeMutant = site.id
        assertEquals(listOf(2, 1), sortedBy("runSort"))
        assertEquals(listOf(1, 2), sortedBy("arrange"))
    }

    @Test
    fun nativeVarargsAreOrdinaryCallsEvenWithAnAnyArrayParameter() {
        val sample = """
            val log = StringBuilder()
            class Sink {
                external fun send(vararg values: Any?)
                external fun ints(vararg values: Int)
                external fun flush()
            }
            external fun sendStatic(tag: Int, vararg values: Any?)
            fun sink(): Sink { log.append("R"); return Sink() }
            fun arg(index: Int): Int { log.append(index); return index }
            fun observe(which: Int): String {
                log.clear()
                try {
                    when (which) {
                        0 -> sink().send(arg(1), null, arg(2))
                        1 -> sink().ints(arg(3), arg(4))
                        2 -> sink().flush()
                        else -> sendStatic(arg(5), arg(6))
                    }
                } catch (e: UnsatisfiedLinkError) {
                    log.append("!")
                }
                return log.toString()
            }
        """.trimIndent()
        val catalog = File(temp, "native.tsv")
        val original = compile(sample, enabled = false)
        val instrumented = compile(sample, catalog)
        val calls = MutantCatalog.read(catalog).filter { it.operator == "RemoveUnitCall" }.sortedBy { it.line }
        assertEquals(4, calls.size)
        val traces = listOf("R12", "R34", "R", "56")
        for ((index, trace) in traces.withIndex()) {
            activeMutant = NO_MUTANT
            assertEquals("$trace!", original.call("observe", index))
            assertEquals("$trace!", instrumented.call("observe", index))
            activeMutant = calls[index].id
            assertEquals(trace, instrumented.call("observe", index))
        }
    }

    @Test
    fun omittingANativeCallStillEvaluatesItsSpreadArgument() {
        val source = """
            import java.util.concurrent.atomic.AtomicReference
            class Sink { external fun send(vararg values: Any?) }
            external fun emit(vararg values: Any?)
            external fun tag(kind: Int, vararg values: Any?)
            fun use(kind: Int, missing: Boolean): String {
                val items = AtomicReference<Array<Any?>>()
                if (!missing) items.set(arrayOf("text"))
                try {
                    when (kind) {
                        0 -> emit(*items.get())
                        1 -> tag(3, *items.get())
                        else -> Sink().send(*items.get())
                    }
                } catch (e: NullPointerException) { return "null" }
                  catch (e: UnsatisfiedLinkError) { return "called" }
                return "skipped"
            }
        """.trimIndent()
        val catalog = File(temp, "spread.tsv")
        val original = compile(source, enabled = false)
        val loader = compile(source, catalog)
        val calls = MutantCatalog.read(catalog).filter {
            it.operator == "RemoveUnitCall" && "*items" in source.lines()[it.line - 1]
        }.sortedBy { it.line }
        assertEquals(3, calls.size)
        for ((i, site) in calls.withIndex()) {
            activeMutant = NO_MUTANT
            for (build in listOf(original, loader)) {
                assertEquals("called", build.call("use", i, false))
                assertEquals("null", build.call("use", i, true))
            }
            activeMutant = site.id
            assertEquals("skipped", loader.call("use", i, false))
            assertEquals("null", loader.call("use", i, true))
        }
    }
}
