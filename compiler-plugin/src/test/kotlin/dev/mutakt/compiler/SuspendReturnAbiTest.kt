package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.net.URLClassLoader
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

/**
 * 반환 변이체가 붙은 suspend 함수의 JVM 규약이 일반 빌드와 같은지 봄. 바로 `return leaf(boxes)`처럼 넘기는 함수는 일반 빌드에서
 * 박싱된 값과 호출자의 Continuation을 그대로 전달하고, 변이체를 켜지 않아도 그 점이 바뀌지 않아야 함.
 *
 * 관찰자는 리플렉션으로 호출하면서 자기 Continuation을 넘기고, 받은 값과 leaf가 받은 Continuation을 `===`로 견줌. 변이체가 없는
 * 제네릭 `tailGeneric`과 명시적으로 `val r: Int`로 푸는 `unboxed`·`unboxedPark`는 대조군임.
 */
class SuspendReturnAbiTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    @Test
    fun aNestedEarlyReturnEscapesTheSuspendReplacement(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val loader = compile("""
            @Suppress("mutakt") suspend fun load(x: Int) = x + 10
            suspend fun read(x: Int?, fallback: Int?): Int {
                return if (x != null) load(x)
                else return fallback ?: return 7
            }
        """.trimIndent(), catalog)
        fun read(x: Int?, fallback: Int?) = loader.call("read", x, fallback, Sink())
        val outer = MutantCatalog.read(catalog).single { it.operator == "ZeroReturn" && it.line == 3 }
        assertEquals(11, read(1, null))
        assertEquals(5, read(null, 5))
        assertEquals(7, read(null, null))
        activeMutant = outer.id
        assertEquals(0, read(1, null))
        assertEquals(5, read(null, 5))
        assertEquals(7, read(null, null))
    }

    private val source = """
        import kotlin.coroutines.Continuation
        import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
        import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

        @Suppress("mutakt") object Obs { @JvmField var seen: Continuation<*>? = null; @JvmField var saved: Continuation<*>? = null }
        @Suppress("mutakt") fun seenCont(): Any? = Obs.seen
        @Suppress("mutakt") fun savedCont(): Any? = Obs.saved
        // 박싱을 풀지 않도록 값 대신 목록을 받음. leaf는 곧바로, park는 나중에 이어서 끝남.
        @Suppress("mutakt") suspend fun <T> leaf(boxes: List<T>): T = suspendCoroutineUninterceptedOrReturn { c -> Obs.seen = c; boxes[0] }
        @Suppress("mutakt") suspend fun <T> park(boxes: List<T>): T = suspendCoroutineUninterceptedOrReturn { c -> Obs.seen = c; Obs.saved = c; COROUTINE_SUSPENDED }

        suspend fun <T> tailGeneric(boxes: List<T>): T = leaf(boxes) // @tailGeneric
        suspend fun tailInt(boxes: List<Int>): Int = leaf(boxes) // @tailInt
        suspend fun tailDouble(boxes: List<Double>): Double = leaf(boxes) // @tailDouble
        suspend fun tailNullable(boxes: List<Int?>): Int? = leaf(boxes) // @tailNullable
        suspend fun parkInt(boxes: List<Int>): Int = park(boxes) // @parkInt
        suspend fun parkDouble(boxes: List<Double>): Double = park(boxes) // @parkDouble
        suspend fun parkNullable(boxes: List<Int?>): Int? = park(boxes) // @parkNullable
        suspend fun unboxed(boxes: List<Int>): Int { val r: Int = leaf(boxes); return r } // @unboxed
        suspend fun unboxedPark(boxes: List<Int>): Int { val r: Int = park(boxes); return r } // @unboxedPark
        suspend fun caught(boxes: List<Int>): Int = try { park(boxes) } catch (e: IllegalStateException) { -2 } // @caught
        suspend fun readInt(boxes: List<Int>): Int = boxes[0] // @readInt
        suspend fun readBoolean(boxes: List<Boolean>): Boolean = boxes[0] // @readBoolean
        suspend fun readString(boxes: List<String?>): String? = boxes[0] // @readString
    """.trimIndent()

    private val lines = source.lines()

    private fun lineOf(name: String) = lines.indexOfFirst { it.trimEnd().endsWith("// @$name") } + 1

    private class Sink : Continuation<Any?> {
        override val context: CoroutineContext = EmptyCoroutineContext
        var done = false
        var value: Any? = null
        var error: Throwable? = null
        override fun resumeWith(result: Result<Any?>) {
            done = true
            value = result.getOrNull()
            error = result.exceptionOrNull()
        }
    }

    // 캐시된 값이 아니라 호출마다 새로 만든 박스여서 `===`가 의미를 가짐.
    private fun box(value: Int): Any = Class.forName("java.lang.Integer").getConstructor(Int::class.javaPrimitiveType).newInstance(value)
    private fun box(value: Double): Any = Class.forName("java.lang.Double").getConstructor(Double::class.javaPrimitiveType).newInstance(value)

    /** 곧바로 끝나는 호출. 값이 같은 객체인지, leaf가 관찰자의 Continuation을 받았는지, 던졌다면 무엇을 던졌는지. */
    private fun immediate(loader: ClassLoader, name: String, element: Any?): String {
        val sink = Sink()
        val result = try {
            loader.call(name, listOf(element), sink)
        } catch (ex: InvocationTargetException) {
            return "threw ${ex.targetException.javaClass.name}"
        }
        return "same=${result === element} continuation=${loader.call("seenCont") === sink} value=$result"
    }

    /** 중단했다가 나중에 [resume]으로 끝나는 호출. 끝난 값이 [expected]와 같은 객체인지도 봄. */
    private fun delayed(loader: ClassLoader, name: String, element: Any?, resume: Result<Any?>, expected: Any? = element): String {
        val sink = Sink()
        val first = try {
            loader.call(name, listOf(element), sink)
        } catch (ex: InvocationTargetException) {
            return "threw ${ex.targetException.javaClass.name}"
        }
        val seen = loader.call("seenCont")
        @Suppress("UNCHECKED_CAST") (loader.call("savedCont") as Continuation<Any?>).resumeWith(resume)
        return "suspended=${first === COROUTINE_SUSPENDED} continuation=${seen === sink} done=${sink.done} " +
            "same=${sink.value === expected} value=${sink.value} error=${sink.error?.javaClass?.name}"
    }

    private val immediateCases: List<Triple<String, String, () -> Any?>> = listOf(
        Triple("tailGeneric", "Int", { box(1000) }),
        Triple("tailInt", "Int", { box(1000) }),
        Triple("tailDouble", "Double", { box(2.5) }),
        Triple("tailNullable", "Int", { box(1000) }),
        Triple("tailNullable", "null", { null }),
        Triple("unboxed", "Int", { box(1000) }),
        // 목록에 몰래 null이 들어온 경우. 일반 빌드가 하는 대로 따라야 함.
        Triple("tailInt", "polluted null", { null }),
        Triple("unboxed", "polluted null", { null }),
        Triple("readInt", "same box", { box(1000) }),
        Triple("readInt", "polluted null", { null }),
        Triple("readBoolean", "polluted null", { null }),
        Triple("readString", "erased element", { box(1000) }),
    )

    private val delayedCases: List<Triple<String, String, (Any?) -> Result<Any?>>> = listOf(
        Triple("parkInt", "Int", { Result.success(it) }),
        Triple("parkDouble", "Double", { Result.success(it) }),
        Triple("parkNullable", "Int", { Result.success(it) }),
        Triple("parkNullable", "null", { Result.success(null) }),
        Triple("unboxedPark", "Int", { Result.success(it) }),
        Triple("parkInt", "polluted null", { Result.success(null) }),
        Triple("unboxedPark", "polluted null", { Result.success(null) }),
        Triple("parkInt", "failure", { Result.failure(IllegalStateException("x")) }),
        Triple("parkInt", "cancelled", { Result.failure(java.util.concurrent.CancellationException("cancel")) }),
        Triple("parkInt", "other failure", { Result.failure(java.io.IOException("io")) }),
        Triple("caught", "recovered failure", { Result.failure(IllegalStateException("x")) }),
        Triple("caught", "other failure", { Result.failure(java.io.IOException("io")) }),
        Triple("caught", "Int", { Result.success(it) }),
    )

    private fun elementFor(name: String) = if (name.endsWith("Double")) box(2.5) else box(1000)

    @Test
    fun `only the forwarding functions with a concrete return type get a return mutant`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        compile(source, catalog)
        val mutants = MutantCatalog.read(catalog)
        fun operators(name: String) = mutants.filter { it.line == lineOf(name) }.map { it.operator }

        assertEquals(emptyList<String>(), operators("tailGeneric"))
        for (name in listOf("tailInt", "tailDouble", "parkInt", "parkDouble", "unboxed", "unboxedPark")) {
            assertEquals(listOf("ZeroReturn"), operators(name), name)
        }
        for (name in listOf("tailNullable", "parkNullable")) assertEquals(listOf("NullReturn"), operators(name), name)
    }

    @Test
    fun `an inactive or unrelated mutant keeps the boxed value, the continuation and the failures of the ordinary build`(@TempDir dir: File) {
        val regular = compile(source, enabled = false)
        val instrumented = compile(source, File(dir, "mutants.tsv"))

        for (id in listOf(NO_MUTANT, ":other#1", "#2147483647")) {
            activeMutant = id
            for ((name, label, element) in immediateCases) {
                val value = element()
                assertEquals(immediate(regular, name, value), immediate(instrumented, name, value), "$name $label $id")
            }
            for ((name, label, resume) in delayedCases) {
                val element = elementFor(name)
                val plain = delayed(regular, name, element, resume(element))
                val inactive = delayed(instrumented, name, element, resume(element))
                assertEquals(plain, inactive, "$name $label $id")
            }
        }
    }

    @Test
    fun `an active return mutant replaces the value whether the call finishes at once or after resuming`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val mutants = MutantCatalog.read(catalog)
        fun site(name: String) = mutants.single { it.line == lineOf(name) }.id

        activeMutant = site("tailInt")
        assertEquals(0, loader.call("tailInt", listOf(box(1000)), Sink()))
        activeMutant = site("tailNullable")
        assertNull(loader.call("tailNullable", listOf(box(1000)), Sink()))
        activeMutant = site("readInt")
        assertEquals(0, loader.call("readInt", listOf(null), Sink()))
        activeMutant = site("readString")
        assertNull(loader.call("readString", listOf(box(1000)), Sink()))
        for (site in mutants.filter { it.line == lineOf("readBoolean") }) {
            activeMutant = site.id
            assertEquals(site.operator == "TrueReturn", loader.call("readBoolean", listOf(null), Sink()))
        }

        activeMutant = site("parkInt")
        val sink = Sink()
        assertEquals(COROUTINE_SUSPENDED, loader.call("parkInt", listOf(box(1000)), sink))
        @Suppress("UNCHECKED_CAST") (loader.call("savedCont") as Continuation<Any?>).resumeWith(Result.success(box(1000)))
        assertEquals(0, sink.value)
        activeMutant = site("parkNullable")
        val nullable = Sink()
        assertEquals(COROUTINE_SUSPENDED, loader.call("parkNullable", listOf(box(1000)), nullable))
        @Suppress("UNCHECKED_CAST") (loader.call("savedCont") as Continuation<Any?>).resumeWith(Result.success(box(1000)))
        assertNull(nullable.value)
        assertEquals(true, nullable.done)
        for (failure in listOf(IllegalStateException("x"), java.util.concurrent.CancellationException("cancel"))) {
            val failed = Sink()
            assertEquals(COROUTINE_SUSPENDED, loader.call("parkNullable", listOf(box(1000)), failed))
            @Suppress("UNCHECKED_CAST") (loader.call("savedCont") as Continuation<Any?>).resumeWith(Result.failure(failure))
            assertEquals(true, failed.done)
            assertTrue(failed.error === failure)
        }
    }

    @Test
    fun `suspend mutations preserve jumps, caller returns, finally and reified type arguments`(@TempDir dir: File) {
        val src = """
            @Suppress("mutakt") suspend fun <T> leaf(x: T): T = x
            suspend fun loop(x: Int): Int {
                while (x != 0) {
                    return leaf(if (x > 0) break else x) // loop return
                }
                return 19
            }
            suspend fun cleanup(x: Int): Int = try { leaf(x) } finally { if (x == 1) return 9 }
            suspend inline fun <reified T> typed(x: Any?): Boolean = leaf(x is T)
            @Suppress("mutakt") suspend fun useType(x: Any?): Boolean = typed<Int>(x)
            suspend inline fun forward(block: () -> Int): Int = block()
            @Suppress("mutakt") suspend fun exit(first: Boolean): Int = forward { if (first) return 8 else 9 }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(src, catalog)
        val regular = compile(src, enabled = false)
        val mutants = MutantCatalog.read(catalog)
        fun sites(line: String, op: String) = mutants.filter { src.lines()[it.line - 1].contains(line) && it.operator == op }
        for (id in listOf(NO_MUTANT, "#2147483647", ":other#1")) {
            activeMutant = id
            for ((name, input) in listOf("loop" to 2, "loop" to -2, "cleanup" to 1, "cleanup" to 3,
                "exit" to true, "exit" to false, "useType" to "text", "useType" to 4)) {
                assertEquals(regular.call(name, input, Sink()), loader.call(name, input, Sink()), "$name $input $id")
            }
        }
        activeMutant = sites("loop return", "ZeroReturn").single().id
        assertEquals(19, loader.call("loop", 2, Sink()))
        assertEquals(0, loader.call("loop", -2, Sink()))
        activeMutant = sites("fun cleanup", "ZeroReturn").minBy { it.column }.id
        assertEquals(9, loader.call("cleanup", 1, Sink()))
        assertEquals(0, loader.call("cleanup", 3, Sink()))
        activeMutant = sites("fun <reified T> typed", "FalseReturn").single().id
        assertEquals(false, loader.call("useType", 4, Sink()))
        assertEquals(emptyList<String>(), sites("fun forward", "ZeroReturn").map { it.id })
        val skipped = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }.filter { it.first() == "suspend_return" }
        val forward = src.lines().indexOfFirst { "fun forward" in it }
        assertEquals(listOf(forward + 1), skipped.map { it[2].toInt() })
        assertEquals("column=${src.lines()[forward].indexOf("block()") + 1}", skipped.single()[3])
    }

    @Test
    fun `a suspending return containing a break to an outer loop stays in its caller`(@TempDir dir: File) {
        val src = """
            import kotlin.coroutines.*
            @Suppress("mutakt") suspend fun step(i: Int, trace: MutableList<Int>, pending: MutableList<Continuation<Int>>): Int {
                trace.add(i)
                return suspendCoroutine { pending.add(it) }
            }
            suspend fun jump(stop: Boolean, trace: MutableList<Int>, pending: MutableList<Continuation<Int>>): Int {
                outer@ while (true) {
                    return try {
                        var i = 0
                        while (i < 2) {
                            if (stop) break@outer
                            i += step(i, trace, pending)
                        }
                        step(7, trace, pending)
                    } finally { trace.add(-1) }
                }
                return 9
            }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val original = compile(src, enabled = false)
        val measured = compile(src, catalog)
        val edit = src.replace("return try {", "try {").replace("} finally { trace.add(-1) }", "} finally { trace.add(-1) }; return 0")
        val hand = compile(edit, enabled = false)
        val returnLine = src.lines().indexOfFirst { "return try" in it } + 1
        val returnColumn = src.lines()[returnLine - 1].indexOf("return try") + 1
        val skipped = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }.filter { it[0] == "suspend_return" }
        assertEquals(listOf(returnLine), skipped.map { it[2].toInt() })
        assertEquals("column=$returnColumn", skipped.single()[3])
        assertTrue(MutantCatalog.read(catalog).none { it.line == returnLine && it.operator == "ZeroReturn" })
        for (loader in listOf(original, measured, hand)) {
            val trace = mutableListOf<Int>()
            val pending = mutableListOf<Continuation<Int>>()
            val sink = Sink()
            assertEquals(9, loader.call("jump", true, trace, pending, sink))
            assertEquals(listOf(-1), trace)
            assertTrue(pending.isEmpty())
            trace.clear()
            assertEquals(COROUTINE_SUSPENDED, loader.call("jump", false, trace, pending, sink))
            for (value in listOf(1, 1, 7)) pending.removeAt(0).resumeWith(Result.success(value))
            assertTrue(pending.isEmpty())
            assertNull(sink.error)
            assertEquals(if (loader === hand) 0 else 7, sink.value)
            assertEquals(listOf(0, 1, 7, -1), trace)
        }
    }

    @Test
    fun `a suspend operand helper preserves the enclosing functions original lambda methods`(@TempDir dir: File) {
        val src = """
            @Suppress("mutakt") suspend fun <T> leaf(values: List<T>): T = values.first()
            @Suppress("mutakt") fun call(f: () -> Int): Int = f()
            @Suppress("mutakt") var seen = ""
            @Suppress("mutakt") fun watched(f: () -> Int): Int { seen += f.javaClass.name; return f() }
            @Suppress("mutakt") suspend fun <A, B> first(a: A, b: B): A = a
            suspend fun inspect(n: Int): Int = leaf(listOf(watched(@kotlin.jvm.JvmSerializableLambda { n })))
            suspend fun erased(xs: List<Int>): Int = first(xs[0], watched(@kotlin.jvm.JvmSerializableLambda { 2 }))
            suspend fun g(n: Int): Int {
                val a = { 1 }
                if (n > 5) {
                    var local = n
                    local += 2
                    return leaf(listOf(call { local })) // scoped return
                }
                val c = { 3 }
                return a() + c()
            }
            fun sibling(n: Int): Int = call { n }
        """.trimIndent()
        for (mode in listOf("indy", "class")) {
            val args = listOf("-Xlambdas=$mode")
            val catalog = File(dir, "$mode.tsv")
            val regular = compile(src, enabled = false, arguments = args)
            val instrumented = compile(src, catalog, arguments = args)
            fun lambdas(loader: ClassLoader) = loader.loadClass("SourceKt").declaredMethods
                .filter { "\$lambda\$" in it.name }.map { it.toGenericString() }.toSet()
            assertEquals(lambdas(regular), lambdas(instrumented), mode)
            if (mode == "indy") assertTrue(lambdas(regular).size >= 4)
            val site = MutantCatalog.read(catalog).single {
                it.operator == "ZeroReturn" && "// scoped return" in src.lines()[it.line - 1]
            }.id
            val observe = MutantCatalog.read(catalog).single {
                it.operator == "ZeroReturn" && "fun inspect(" in src.lines()[it.line - 1]
            }.id
            for (active in listOf(NO_MUTANT, ":foreign#1", observe)) {
                activeMutant = active
                regular.call("setSeen", "")
                instrumented.call("setSeen", "")
                val value = regular.call("inspect", 42, Sink())
                assertEquals(if (active == observe) 0 else value, instrumented.call("inspect", 42, Sink()))
                assertEquals(regular.call("getSeen"), instrumented.call("getSeen"), "$mode $active operand")
                assertEquals(regular.call("erased", listOf(null), Sink()), instrumented.call("erased", listOf(null), Sink()))
                assertEquals(regular.call("getSeen"), instrumented.call("getSeen"), "$mode $active erased argument")
            }
            for (active in listOf(NO_MUTANT, ":foreign#1", site)) {
                activeMutant = active
                for (n in listOf(1, 7)) {
                    val expected = if (active == site && n == 7) 0 else regular.call("g", n, Sink())
                    assertEquals(expected, instrumented.call("g", n, Sink()), "$mode $active $n")
                }
            }
        }
    }

    @Test
    fun `local suspend functions and anonymous classes keep their native names and independent return sites`(@TempDir dir: File) {
        val src = source + "\n" + """
            @Suppress("mutakt") var observed = ""
            suspend fun enclosing(boxes: List<Int>, takeFirst: Boolean): Int {
                suspend fun nested(): Int = leaf(boxes) // nested return
                val o = object { override fun toString() = "o" }
                observed = o.javaClass.name
                if (takeFirst) return nested() // first return
                return leaf(boxes) // last return
            }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val plain = compile(src, enabled = false)
        val instrumented = compile(src, catalog)
        fun classes(loader: ClassLoader): Set<String> {
            val root = File((loader as URLClassLoader).getURLs().single().toURI())
            return root.walkTopDown().filter { it.extension == "class" }.map {
                it.relativeTo(root).invariantSeparatorsPath.removeSuffix(".class").replace('/', '.')
            }.toSet()
        }
        val generated = classes(instrumented)
        for (name in generated) Class.forName(name, false, instrumented).declaredMethods
        // 도우미는 따로 둔 SourceKt$mutakt와 그 Continuation 클래스에만 있음.
        assertEquals(classes(plain), generated.filterNot { it.startsWith("SourceKt\$mutakt") }.toSet())
        fun id(marker: String) = MutantCatalog.read(catalog).single {
            it.operator == "ZeroReturn" && marker in src.lines()[it.line - 1]
        }.id
        // 지역 함수는 도우미 클래스에서 부를 수 없어 그 반환은 범위 기록에 남음.
        val skipped = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }.filter { it.first() == "suspend_return" }
        assertEquals(listOf(src.lines().indexOfFirst { "// first return" in it } + 1), skipped.map { it[2].toInt() })
        val last = id("// last return")
        val nested = id("// nested return")
        val element = box(1000)
        fun run(loader: ClassLoader, takeFirst: Boolean): List<Any?> {
            val sink = Sink()
            val result = loader.call("enclosing", listOf(element), takeFirst, sink)
            return listOf(result, result === element, loader.call("seenCont") === sink, loader.call("getObserved"))
        }
        val name = run(plain, true).last()
        for (active in listOf(NO_MUTANT, ":foreign#1", last, nested)) {
            activeMutant = active
            for (takeFirst in listOf(false, true)) {
                if ((takeFirst && active == nested) || (!takeFirst && active == last)) {
                    val result = run(instrumented, takeFirst)
                    assertEquals(0, result.first())
                    assertEquals(name, result.last())
                } else {
                    assertEquals(run(plain, takeFirst), run(instrumented, takeFirst), "$active $takeFirst")
                }
            }
        }
    }
}
