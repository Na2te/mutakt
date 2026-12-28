package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.ClassWriter
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import org.jetbrains.org.objectweb.asm.tree.InvokeDynamicInsnNode
import java.io.File
import java.net.URLClassLoader
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

class SuspendInlineArgumentTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    @Test
    fun anOrdinaryInlineArgumentDoesNotNeedASuspendHelper(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val loader = compile("""
            inline fun via(block: () -> Int): Int = block() + 1
            @Suppress("mutakt") fun observe(): List<Int> {
                var calls = 0
                val result = via { calls++; 5 }
                return listOf(result, calls)
            }
        """.trimIndent(), catalog)
        val replacement = MutantCatalog.read(catalog).single { it.operator == "ZeroReturn" }
        assertEquals(listOf(6, 1), loader.call("observe"))
        activeMutant = replacement.id
        assertEquals(listOf(0, 1), loader.call("observe"))
    }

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
    fun `collection prefixes of a suspend delegate keep their JVM classes with either producer`(@TempDir dir: File) {
        val producer = """
            package external
            import kotlin.coroutines.intrinsics.*
            @Suppress("mutakt") suspend fun leaf(xs: List<Int>, trace: MutableList<Any>, park: Boolean): Int =
                suspendCoroutineUninterceptedOrReturn { c ->
                    trace.add(xs.javaClass.name); trace.add(c)
                    if (park) COROUTINE_SUSPENDED else xs[0]
                }
            suspend inline fun <reified T> reif(xs: List<Any>, t: MutableList<Any>, p: Boolean): Int =
                leaf(listOf(if (xs[0] is T) 1 else 0), t, p)
            suspend inline fun mapped(xs: List<Int>, t: MutableList<Any>, p: Boolean): Int =
                leaf(xs.map { it + 1 }, t, p)
            suspend inline fun <reified T> holder(xs: List<Int>, t: MutableList<Any>, p: Boolean): Int =
                leaf(listOf(xs[0] + if (T::class == Int::class) 1 else 0), t, p)
            suspend inline fun declared(xs: List<Int>, t: MutableList<Any>, p: Boolean): Int {
                t.add(object { override fun toString() = "token" })
                return leaf(xs, t, p)
            }
            suspend inline fun rotate(xs: List<Int>, t: MutableList<Any>, p: Boolean): Int =
                leaf(listOf(Integer.rotateLeft(xs[0], 2)), t, p)
            @Suppress("mutakt") fun record(t: MutableList<Any>, op: java.util.function.IntUnaryOperator): Int {
                t.add(op)
                return op.applyAsInt(3)
            }
            suspend inline fun sam(xs: List<Int>, t: MutableList<Any>, p: Boolean): Int =
                leaf(listOf(record(t) { n -> n + xs[0] }), t, p)
            suspend inline fun concat(xs: List<Int>, t: MutableList<Any>, p: Boolean): Int {
                t.add("v=" + xs[0])
                return leaf(xs, t, p)
            }
            suspend inline fun escape(xs: List<Int>, t: MutableList<Any>, p: Boolean): Int =
                suspendCoroutineUninterceptedOrReturn { c ->
                    t.add(c)
                    if (p) COROUTINE_SUSPENDED else xs[0]
                }
        """.trimIndent()
        val names = listOf("reif", "mapped", "holder", "rotate", "declared", "sam", "concat", "escape")
        val calls = listOf("reif<Int>", "mapped", "holder<Int>", "rotate", "declared", "sam", "concat", "escape")
        val src = names.zip(calls).joinToString("\n") { (name, call) ->
            "suspend fun $name(xs: List<Int>, t: MutableList<Any>, p: Boolean): Int = external.$call(xs, t, p)"
        }
        for (mode in listOf("indy", "class")) for (instrumentProducer in listOf(false, true)) {
            val flags = listOf("-jvm-target", "17", "-Xlambdas=$mode", "-Xsam-conversions=indy", "-Xstring-concat=indy-with-constants")
            val catalog = File(dir, "$mode-$instrumentProducer.tsv")
            val library = compile(producer, enabled = instrumentProducer, module = ":lib", arguments = flags) as URLClassLoader
            val classNode = ClassNode()
            library.getResourceAsStream("external/SourceKt.class")!!.use { ClassReader(it.readBytes()).accept(classNode, ClassReader.SKIP_DEBUG) }
            assertTrue(classNode.methods.single { it.name == "concat" }.instructions.any { it is InvokeDynamicInsnNode })
            fun consumer(enabled: Boolean): ClassLoader {
                val output = compile(src, catalog.takeIf { enabled }, module = ":b", enabled = enabled,
                    additionalClasspath = listOf(File(library.urLs.single().toURI())), arguments = flags) as URLClassLoader
                return URLClassLoader(output.urLs, library)
            }
            val plain = consumer(false)
            val instrumented = consumer(true)
            val sites = MutantCatalog.read(catalog)
            assertEquals(listOf(1, 2, 3, 4), sites.map { it.line })
            assertEquals(listOf(5, 6, 7, 8), File(dir, SCOPE_FILE_NAME).readLines().filter { it.startsWith("suspend_return\t") }.map { it.split('\t')[2].toInt() })
            for (id in listOf(NO_MUTANT, ":other#0") + sites.map { it.id }) {
                activeMutant = id
                for ((index, name) in names.withIndex()) for (park in listOf(false, true)) {
                    val selected = sites.any { it.line == index + 1 && it.id == id }
                    val nativeTrace = mutableListOf<Any>()
                    val trace = mutableListOf<Any>()
                    val native = Sink()
                    val sink = Sink()
                    val original = plain.call(name, listOf(1000), nativeTrace, park, native)
                    val actual = instrumented.call(name, listOf(1000), trace, park, sink)
                    // Compare the concrete collection class and every anonymous object allocated by the expansion.
                    fun prefix(events: List<Any>) = events.dropLast(1).map {
                        if (it is String) it else it.javaClass.name.substringBefore("\$\$Lambda")
                    }
                    assertEquals(prefix(nativeTrace), prefix(trace), "$mode $instrumentProducer $name $id")
                    if (!selected) assertEquals(nativeTrace.last() === native, trace.last() === sink)
                    if (park) {
                        assertSame(COROUTINE_SUSPENDED, original)
                        assertSame(COROUTINE_SUSPENDED, actual)
                        val box: Any = Integer::class.java.getConstructor(Int::class.javaPrimitiveType).newInstance(1000)
                        @Suppress("UNCHECKED_CAST")
                        (nativeTrace.last() as Continuation<Any?>).resumeWith(Result.success(box))
                        @Suppress("UNCHECKED_CAST")
                        (trace.last() as Continuation<Any?>).resumeWith(Result.success(box))
                        if (selected) assertEquals(0, sink.completed!!.getOrThrow())
                        else assertSame(native.completed!!.getOrThrow(), sink.completed!!.getOrThrow())
                    } else assertEquals(if (selected) 0 else original, actual)
                }
            }
        }
    }

    @Test
    fun `a binary suspend call preserves the reified type used for an observable argument`(@TempDir dir: File) {
        val library = compile("""
            package other
            import kotlin.coroutines.intrinsics.*
            suspend fun consume(code: Int, trace: MutableList<Int>): Int {
                trace.add(code)
                return suspendCoroutineUninterceptedOrReturn { if (code < 0) COROUTINE_SUSPENDED else code }
            }
            suspend inline fun <reified T> dispatch(value: Any?, trace: MutableList<Int>): Int =
                consume(if (value is T) 7 else 9, trace)
        """.trimIndent(), enabled = false) as URLClassLoader
        val source = """
            import other.dispatch
            suspend inline fun <reified R> forward(x: Any?, trace: MutableList<Int>): Int = dispatch<R>(x, trace)
            @Suppress("mutakt") suspend fun strings(x: Any?, trace: MutableList<Int>) = forward<String>(x, trace)
            suspend fun concrete(x: Any?, trace: MutableList<Int>): Int = dispatch<String>(x, trace)
        """.trimIndent()
        val catalog = File(dir, "sites.tsv")
        fun client(text: String, enabled: Boolean): URLClassLoader {
            val compiled = compile(text, catalog.takeIf { enabled }, enabled = enabled,
                additionalClasspath = listOf(File(library.urLs.single().toURI()))) as URLClassLoader
            return URLClassLoader(compiled.urLs, library)
        }
        val original = client(source, false)
        val measured = client(source, true)
        val edited = client(source.replace("= dispatch<R>(x, trace)", "{ dispatch<R>(x, trace); return 0 }"), false)
        val concreteLine = source.lines().indexOfFirst { "fun concrete(" in it } + 1
        val sites = MutantCatalog.read(catalog).filter { it.operator == "ZeroReturn" }
        assertEquals(listOf(concreteLine), sites.map { it.line })
        val forwardLine = source.lines().indexOfFirst { "fun <reified R> forward(" in it } + 1
        val skips = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }.filter { it[0] == "suspend_return" }
        assertEquals(listOf(forwardLine), skips.map { it[2].toInt() })
        for (input in listOf(null, 42, "text")) {
            val argument = if (input is String) 7 else 9
            fun probe(loader: ClassLoader, name: String): Pair<Any?, List<Int>> {
                val trace = mutableListOf<Int>()
                return loader.call(name, input, trace, Sink()) to trace
            }
            activeMutant = NO_MUTANT
            assertEquals(argument to listOf(argument), probe(original, "strings"))
            assertEquals(probe(original, "strings"), probe(measured, "strings"))
            assertEquals(0 to listOf(argument), probe(edited, "strings"))
            activeMutant = sites.single().id
            assertEquals(0 to listOf(argument), probe(measured, "concrete"))
        }
    }

    @Test
    fun `the suspended marker passes through two instrumented modules without hiding either return`(@TempDir dir: File) {
        val base = compile("package leaf\nsuspend inline fun <T> first(xs: List<T>): T = xs[0]", enabled = false) as URLClassLoader
        val middleCatalog = File(dir, "middle/mutants.tsv")
        val appCatalog = File(dir, "app/mutants.tsv")
        fun classes(loader: URLClassLoader) = File(loader.urLs.single().toURI())
        val middle = compile("package middle\nsuspend inline fun relay(xs: List<Any?>): Any? = leaf.first(xs)",
            middleCatalog, module = ":middle", additionalClasspath = listOf(classes(base))) as URLClassLoader
        val app = compile("suspend fun outer(xs: List<Any?>): Any? = middle.relay(xs)",
            appCatalog, module = ":app", additionalClasspath = listOf(classes(base), classes(middle))) as URLClassLoader
        val returns = listOf(middleCatalog, appCatalog).map { MutantCatalog.read(it).single() }
        assertTrue(returns.all { it.operator == "NullReturn" })
        URLClassLoader(app.urLs + middle.urLs + base.urLs, base.parent).use { client ->
            val token = Any()
            for (id in listOf(NO_MUTANT, ":other#1") + returns.map { it.id }) {
                activeMutant = id
                val selected = returns.any { it.id == id }
                val sink = Sink()
                assertSame(if (selected) null else token, client.call("outer", listOf(token), sink), id)
                assertSame(COROUTINE_SUSPENDED, client.call("outer", listOf(COROUTINE_SUSPENDED), sink), id)
                assertNull(sink.completed)
            }
        }
    }

    @Test
    fun anInlinedReadOfTheCallerContextKeepsTheOriginalContinuation(@TempDir dir: File) {
        val producer = """
            package other
            import kotlin.coroutines.coroutineContext
            suspend inline fun context() = coroutineContext
        """.trimIndent()
        val external = compile(producer, enabled = false) as URLClassLoader
        val dependency = listOf(File(external.urLs.single().toURI()))
        // Model a processed dependency with only its public method left. The load of the
        // continuation slot is then the only clue that this function needs the caller.
        val binary = File(dependency.single(), "other/SourceKt.class")
        val node = ClassNode()
        ClassReader(binary.readBytes()).accept(node, 0)
        node.methods.removeAll { it.name == "context\$\$forInline" }
        val writer = ClassWriter(0)
        node.accept(writer)
        binary.writeBytes(writer.toByteArray())
        val source = "suspend fun read(): Any? = other.context()"
        val catalog = File(dir, "result.tsv")
        val output = compile(source, catalog, additionalClasspath = dependency) as URLClassLoader
        val caller = Sink()
        assertSame(caller.context, URLClassLoader(output.urLs, external).call("read", caller))
        assertTrue(MutantCatalog.read(catalog).isEmpty())
        val skips = File(dir, SCOPE_FILE_NAME).readLines().filter { it.startsWith("suspend_return\t") }
        assertEquals(1, skips.size)
        assertTrue("inline expansion" in skips.single())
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
            suspend fun resumedExit(trace: MutableList<Any>): Int =
                other.forward { // @resumedExit
                    if (waitFor(trace) == 7) return 11
                    9
                }
        """.trimIndent()
        for (mode in listOf("indy", "class")) {
            val args = listOf("-Xlambdas=$mode")
            val catalog = File(dir, "$mode.tsv")
            fun consumer(catalogFile: File?): URLClassLoader {
                val output = compile(src, catalogFile, enabled = catalogFile != null, arguments = args, additionalClasspath = dependency)
                return URLClassLoader((output as URLClassLoader).urLs, external)
            }
            val plain = consumer(null)
            val instrumented = consumer(catalog)
            val sites = MutantCatalog.read(catalog)
            fun line(marker: String) = src.lines().indexOfFirst { it.endsWith("// @$marker") } + 1
            fun id(marker: String) = sites.single { it.line == line(marker) }.id
            val skipped = File(dir, SCOPE_FILE_NAME).readLines().filter { it.startsWith("suspend_return\t") }
            assertEquals(listOf(line("delayed"), line("resumedExit")), skipped.map { it.split('\t')[2].toInt() }, mode)
            val value: Any = java.lang.Integer::class.java.getConstructor(Int::class.javaPrimitiveType).newInstance(1000)
            for (active in listOf(NO_MUTANT, ":other#0", id("token"), id("raw"), id("nonlocal"), id("tail"), id("typed"))) {
                activeMutant = active
                val trace = mutableListOf<Any>()
                val token = instrumented.call("token", trace, Sink())
                assertEquals(plain.call("token", mutableListOf<Any>(), Sink())!!.javaClass.name, trace.single().javaClass.name)
                assertSame(if (active == id("token")) null else trace[0], token)
                for (box in listOf(value, null, Any(), COROUTINE_SUSPENDED)) {
                    val original = runCatching { plain.call("raw", listOf(box), Sink()) }
                    val actual = runCatching { instrumented.call("raw", listOf(box), Sink()) }
                    assertEquals(original.exceptionOrNull()?.cause?.javaClass, actual.exceptionOrNull()?.cause?.javaClass)
                    if (original.isSuccess) {
                        if (original.getOrThrow() === COROUTINE_SUSPENDED) assertSame(COROUTINE_SUSPENDED, actual.getOrThrow())
                        else if (active == id("raw")) assertEquals(0, actual.getOrThrow())
                        else assertSame(original.getOrThrow(), actual.getOrThrow())
                    }
                }
                assertEquals(8, instrumented.call("nonlocal", true, Sink()))
                assertEquals(if (active == id("nonlocal")) 0 else 9, instrumented.call("nonlocal", false, Sink()))
                for (input in listOf("s", value)) {
                    assertEquals(if (active == id("typed")) 0 else plain.call("typed", input, Sink()), instrumented.call("typed", input, Sink()))
                }
                assertEquals(8, instrumented.call("delayed", true, mutableListOf<Any>(), Sink()))
                val failure = IllegalStateException("resume")
                for (outcome in listOf(Result.success(7), Result.success(8), Result.failure(failure))) {
                    val caller = Sink()
                    val calls = mutableListOf<Any>()
                    assertSame(COROUTINE_SUSPENDED, instrumented.call("resumedExit", calls, caller))
                    @Suppress("UNCHECKED_CAST")
                    (calls.single() as Continuation<Int>).resumeWith(outcome)
                    if (outcome.isFailure) assertSame(failure, caller.completed!!.exceptionOrNull())
                    else assertEquals(if (outcome.getOrThrow() == 7) 11 else 9, caller.completed!!.getOrThrow())
                }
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
