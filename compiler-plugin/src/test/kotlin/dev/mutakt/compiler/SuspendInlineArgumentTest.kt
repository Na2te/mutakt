package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URLClassLoader
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

class SuspendInlineArgumentTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    private val library = """
        package other
        import kotlin.coroutines.intrinsics.*
        inline fun <reified T> tag(trace: MutableList<Any>): Any = object {
            init { trace.add(this) }
            override fun toString() = T::class.java.simpleName
        }
        suspend inline fun <reified T> suspendTag(trace: MutableList<Any>, park: Boolean): Any {
            val token = tag<T>(trace)
            if (!park) return token
            return suspendCoroutineUninterceptedOrReturn { c -> trace.add(c); COROUTINE_SUSPENDED }
        }
        suspend inline fun <reified T> immediateTag(trace: MutableList<Any>) = tag<T>(trace)
        suspend inline fun <T> raw(xs: List<T>): T = xs[0]
        suspend inline fun forward(block: () -> Int): Int = block()
        suspend inline fun <T> forwardSuspending(noinline block: suspend () -> T): T = block()
        suspend fun flag(matches: Boolean) = if (matches) 7 else 8
        suspend inline fun <reified T> typed(value: Any): Int = flag(value is T)
    """.trimIndent()

    private val source = """
        import other.*
        import kotlin.coroutines.intrinsics.*
        @Suppress("mutakt") suspend fun pass(value: Any, trace: MutableList<Any>, park: Boolean): Any =
            suspendCoroutineUninterceptedOrReturn { c -> trace.add(c); if (park) COROUTINE_SUSPENDED else value }
        @Suppress("mutakt") suspend fun <T> first(x: T, token: Any): T = x
        @Suppress("mutakt") suspend inline fun <reified T> immediate(value: Any): Any = value
        suspend fun argument(trace: MutableList<Any>, park: Boolean): Any? = pass(tag<String>(trace), trace, park)
        suspend fun suspendedArgument(trace: MutableList<Any>, park: Boolean): Any? = pass(suspendTag<String>(trace, park), trace, false)
        suspend fun direct(trace: MutableList<Any>, park: Boolean): Any? = suspendTag<String>(trace, park)
        suspend fun visible(value: Any): Any? = immediate<String>(value)
        suspend fun erased(xs: List<Int>, trace: MutableList<Any>): Int = first(xs[0], tag<String>(trace))
    """.trimIndent()

    private class Sink : Continuation<Any?> {
        override val context = EmptyCoroutineContext
        var completed: Result<Any?>? = null
        override fun resumeWith(result: Result<Any?>) { completed = result }
    }

    @Test
    fun `binary inline returns distinguish an immediate expansion from a suspending inline argument`(@TempDir dir: File) {
        val external = compile(library, enabled = false) as URLClassLoader
        val dependency = listOf(File(external.urLs.single().toURI()))
        val src = """
            import kotlin.coroutines.intrinsics.*
            @Suppress("mutakt") suspend fun waitFor(trace: MutableList<Any>): Int =
                suspendCoroutineUninterceptedOrReturn { c -> trace.add(c); COROUTINE_SUSPENDED }
            suspend fun token(trace: MutableList<Any>): Any? = other.immediateTag<String>(trace) // @token
            suspend fun raw(xs: List<Int>): Int = other.raw(xs) // @raw
            suspend fun nonlocal(early: Boolean): Int =
                other.forward { // @nonlocal
                    if (early) return 8
                    9
                }
            suspend fun delayed(early: Boolean, trace: MutableList<Any>): Int =
                other.forward { // @delayed
                    if (early) return 8
                    waitFor(trace)
                }
            suspend fun tail(trace: MutableList<Any>): Int = other.forwardSuspending { waitFor(trace) } // @tail
            suspend fun typed(value: Any): Int = other.typed<String>(value) // @typed
        """.trimIndent()
        for (mode in listOf("indy", "class")) {
            val args = listOf("-Xlambdas=$mode")
            val plain = compile(src, enabled = false, arguments = args, additionalClasspath = dependency)
            val catalog = File(dir, "$mode.tsv")
            val instrumented = compile(src, catalog, arguments = args, additionalClasspath = dependency)
            val sites = MutantCatalog.read(catalog)
            fun line(marker: String) = src.lines().indexOfFirst { it.endsWith("// @$marker") } + 1
            fun id(marker: String) = sites.single { it.line == line(marker) }.id
            val skipped = File(dir, SCOPE_FILE_NAME).readLines().filter { it.startsWith("suspend_return\t") }
            assertEquals(listOf(line("delayed")), skipped.map { it.split('\t')[2].toInt() }, mode)
            val value: Any = java.lang.Integer::class.java.getConstructor(Int::class.javaPrimitiveType).newInstance(1000)
            for (active in listOf(NO_MUTANT, ":other#0", id("token"), id("raw"), id("nonlocal"), id("tail"), id("typed"))) {
                activeMutant = active
                val trace = mutableListOf<Any>()
                val token = instrumented.call("token", trace, Sink())
                assertEquals(plain.call("token", mutableListOf<Any>(), Sink())!!.javaClass.name, trace.single().javaClass.name)
                assertSame(if (active == id("token")) null else trace[0], token)
                for (box in listOf(value, null, Any())) {
                    val original = runCatching { plain.call("raw", listOf(box), Sink()) }
                    val actual = runCatching { instrumented.call("raw", listOf(box), Sink()) }
                    assertEquals(original.exceptionOrNull()?.cause?.javaClass, actual.exceptionOrNull()?.cause?.javaClass)
                    if (original.isSuccess) {
                        if (active == id("raw")) assertEquals(0, actual.getOrThrow())
                        else assertSame(original.getOrThrow(), actual.getOrThrow())
                    }
                }
                assertEquals(8, instrumented.call("nonlocal", true, Sink()))
                assertEquals(if (active == id("nonlocal")) 0 else 9, instrumented.call("nonlocal", false, Sink()))
                for (input in listOf("s", value)) {
                    assertEquals(if (active == id("typed")) 0 else plain.call("typed", input, Sink()), instrumented.call("typed", input, Sink()))
                }
                assertEquals(8, instrumented.call("delayed", true, mutableListOf<Any>(), Sink()))
                for (name in listOf("delayed", "tail")) {
                    fun run(loader: ClassLoader, sink: Sink, calls: MutableList<Any>): Any? =
                        if (name == "delayed") loader.call(name, false, calls, sink) else loader.call(name, calls, sink)
                    val caller = Sink()
                    val native = mutableListOf<Any>()
                    assertSame(COROUTINE_SUSPENDED, run(plain, caller, native))
                    val sink = Sink()
                    val saved = mutableListOf<Any>()
                    assertSame(COROUTINE_SUSPENDED, run(instrumented, sink, saved))
                    val selected = name == "tail" && active == id("tail")
                    if (!selected) assertEquals(native.single() === caller, saved.single() === sink)
                    @Suppress("UNCHECKED_CAST")
                    (native.single() as Continuation<Any?>).resumeWith(Result.success(value))
                    @Suppress("UNCHECKED_CAST")
                    (saved.single() as Continuation<Any?>).resumeWith(Result.success(value))
                    if (selected) assertEquals(0, sink.completed!!.getOrThrow())
                    else {
                        assertEquals(caller.completed!!.getOrThrow(), sink.completed!!.getOrThrow())
                        assertEquals(caller.completed!!.getOrThrow() === value, sink.completed!!.getOrThrow() === value)
                    }
                }
            }
        }
    }

    @Test
    fun `inline objects are evaluated once at their original call site on selected and native returns`(@TempDir dir: File) {
        val external = compile(library, enabled = false) as URLClassLoader
        val dependency = listOf(File(external.urLs.single().toURI()))
        for (mode in listOf("class", "indy")) {
            val args = listOf("-Xlambdas=$mode")
            val catalog = File(dir, "$mode.tsv")
            val plain = compile(source, enabled = false, arguments = args, additionalClasspath = dependency)
            val instrumented = compile(source, catalog, module = ":probe", arguments = args, additionalClasspath = dependency)
            fun line(name: String) = source.lines().indexOfFirst { it.startsWith("suspend fun $name(") } + 1
            val sites = MutantCatalog.read(catalog)
            val names = listOf("argument", "suspendedArgument", "visible")
            assertEquals(names.map { line(it) to "NullReturn" }, sites.map { it.line to it.operator })
            val skipped = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }.filter { it[0] == "suspend_return" }
            assertEquals(setOf(line("direct"), line("erased")), skipped.map { it[2].toInt() }.toSet())

            val value = Any()
            for (id in listOf(NO_MUTANT, ":other#0", ":probe#99999") + sites.map { it.id }) {
                activeMutant = id
                val directTrace = mutableListOf<Any>()
                val direct = instrumented.call("direct", directTrace, false, Sink())
                assertSame(directTrace.single(), direct)
                assertEquals(plain.call("direct", mutableListOf<Any>(), false, Sink())!!.javaClass.name, direct!!.javaClass.name)
                directTrace.clear()
                val directCaller = Sink()
                assertSame(COROUTINE_SUSPENDED, instrumented.call("direct", directTrace, true, directCaller))
                assertSame(directCaller, directTrace[1])
                val visible = instrumented.call("visible", value, Sink())
                if (id == sites.single { it.line == line("visible") }.id) assertNull(visible) else assertSame(value, visible)
                // An Int temporary for the erased first argument would introduce an unbox/checkcast.
                for (element in listOf(null, value)) {
                    val trace = mutableListOf<Any>()
                    assertSame(element, instrumented.call("erased", listOf(element), trace, Sink()))
                    val native = mutableListOf<Any>()
                    assertSame(element, plain.call("erased", listOf(element), native, Sink()))
                    assertEquals(native.single().javaClass.name, trace.single().javaClass.name)
                }
                for (name in listOf("argument", "suspendedArgument")) {
                    val selected = sites.single { it.line == line(name) }.id == id
                    for (park in listOf(false, true)) {
                        val native = mutableListOf<Any>()
                        val caller = Sink()
                        plain.call(name, native, park, caller)
                        val trace = mutableListOf<Any>()
                        val sink = Sink()
                        val result = instrumented.call(name, trace, park, sink)
                        assertEquals(2, trace.size, "$mode $name $id")
                        assertEquals(native[0].javaClass.name, trace[0].javaClass.name, "$mode $name $id")
                        if (!selected) assertEquals(native[1] === caller, trace[1] === sink)
                        if (park) {
                            assertSame(COROUTINE_SUSPENDED, result)
                            @Suppress("UNCHECKED_CAST")
                            (trace[1] as Continuation<Any?>).resumeWith(Result.success(trace[0]))
                            assertSame(if (selected) null else trace[0], sink.completed!!.getOrThrow())
                            val failure = IllegalStateException(name)
                            trace.clear()
                            val failed = Sink()
                            assertSame(COROUTINE_SUSPENDED, instrumented.call(name, trace, true, failed))
                            @Suppress("UNCHECKED_CAST")
                            (trace[1] as Continuation<Any?>).resumeWith(Result.failure(failure))
                            assertSame(failure, failed.completed!!.exceptionOrNull())
                            assertEquals(2, trace.size, "a failed argument must not run the outer call")
                        } else assertSame(if (selected) null else trace[0], result)
                    }
                }
            }
        }
    }
}
