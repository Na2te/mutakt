package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.net.URLClassLoader
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.Continuation
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.coroutines.jvm.internal.CoroutineStackFrame
import kotlin.coroutines.startCoroutine

/** 다른 모듈의 suspend 함수가 Continuation을 들고 있다가 자기 스레드에서 재개할 때, 꼬리 호출의 반환 변이체가 기준 빌드처럼 동작하는지 봄. */
class SuspendExternalContinuationTest {
    private val dispatcher = Dispatcher()
    private val tag = Tag()

    @AfterEach fun reset() {
        activeMutant = NO_MUTANT
        dispatcher.close()
    }

    private val librarySource = """
        package lib

        import kotlin.concurrent.thread
        import kotlin.coroutines.Continuation
        import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
        import kotlin.coroutines.intrinsics.intercepted
        import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

        private val log = StringBuilder()
        private var finishNow: List<Any?> = emptyList()
        private var received: Continuation<*>? = null
        private var calledOn: String? = null
        private var pending: Continuation<*>? = null

        fun arg(label: String): String { log.append(label).append(' '); return label }

        suspend fun g(first: String, second: String): Int =
            suspendCoroutineUninterceptedOrReturn { keep(it, "g(" + first + ", " + second + ")") }
        suspend fun gOrNull(first: String, second: String): Int? =
            suspendCoroutineUninterceptedOrReturn { keep(it, "gOrNull(" + first + ", " + second + ")") }

        // 준비한 값으로 바로 끝나거나 준비한 예외를 던짐. 준비한 것이 없으면 가로챈 Continuation을 들고 중단함.
        private fun <T> keep(continuation: Continuation<T>, call: String): Any? {
            log.append(call)
            received = continuation
            calledOn = Thread.currentThread().name
            if (finishNow.isEmpty()) {
                pending = continuation.intercepted()
                return COROUTINE_SUSPENDED
            }
            val now = finishNow[0]
            if (now is Throwable) throw now
            return now
        }

        fun prepare(now: List<Any?>) { finishNow = now; log.setLength(0); received = null; calledOn = null; pending = null }
        fun observed(): List<Any?> = listOf(received, calledOn, log.toString())

        // 콜백 기반 클라이언트처럼 라이브러리 자신의 스레드에서 재개함.
        fun resumeLater(value: Any?, error: Throwable?): Thread = thread(name = "lib-resumer") {
            val result: Result<Any?> = if (error == null) Result.success(value) else Result.failure(error)
            @Suppress("UNCHECKED_CAST") (pending as Continuation<Any?>).resumeWith(result)
        }
    """.trimIndent()

    private val tailCalls = """
        import lib.arg
        import lib.g
        import lib.gOrNull

        suspend fun f(): Int = g(arg("first"), arg("second"))
        suspend fun fOrNull(): Int? = gOrNull(arg("first"), arg("second"))
    """.trimIndent()

    // 반환 변이체가 대신하는 원본 수정. 호출은 그대로 하고 상수를 돌려줌.
    private val directEdit = """
        import lib.arg
        import lib.g
        import lib.gOrNull

        suspend fun f(): Int { g(arg("first"), arg("second")); return 0 }
        suspend fun fOrNull(): Int? { gOrNull(arg("first"), arg("second")); return null }
    """.trimIndent()

    private val library by lazy { (compile(librarySource, enabled = false) as URLClassLoader).linkAll() }

    // 두 모듈이 한 런타임 클래스패스에 놓이듯 소비자 클래스를 라이브러리 클래스로더 아래에서 읽음.
    private fun consumer(text: String, catalog: File? = null, enabled: Boolean = true): URLClassLoader {
        val libraryDir = File(library.urLs.single().toURI())
        val compiled = compile(text, catalog, module = ":app", enabled = enabled, additionalClasspath = listOf(libraryDir))
        return URLClassLoader((compiled as URLClassLoader).urLs, library).linkAll()
    }

    private fun instrument(dir: File): Pair<URLClassLoader, Map<String, String>> {
        val catalog = File(dir, "app.tsv")
        val loader = consumer(tailCalls, catalog)
        val mutants = MutantCatalog.read(catalog)
        assertEquals(2, mutants.size, "$mutants")
        val ids = mapOf("f" to "ZeroReturn", "fOrNull" to "NullReturn").mapValues { (_, op) -> mutants.single { it.operator == op }.id }
        return loader to ids
    }

    // URLClassLoader로 읽은 클래스는 JVM이 검증함. 실행하지 않는 클래스까지 링크해 검증기를 거치게 함.
    private fun URLClassLoader.linkAll(): URLClassLoader {
        val root = File(urLs.single().toURI())
        for (file in root.walkTopDown().filter { it.extension == "class" }) {
            val name = file.relativeTo(root).invariantSeparatorsPath.removeSuffix(".class").replace('/', '.')
            Class.forName(name, false, this).declaredMethods
        }
        return this
    }

    private fun ClassLoader.lib(name: String, vararg args: Any?): Any? =
        loadClass("lib.SourceKt").methods.single { it.name == name }.invoke(null, *args)

    private fun box(value: Int): Any = Class.forName("java.lang.Integer").getConstructor(Int::class.javaPrimitiveType).newInstance(value)

    // 매번 새 객체를 만들어서 `===`는 이번 실행에서 g가 넘긴 객체에만 맞음.
    private class Plan(val label: String, val delayed: Boolean, val delivered: () -> Any?)

    private val plans = listOf(
        Plan("value", false) { box(1000) },
        Plan("null", false) { null },
        Plan("failure", false) { IllegalStateException("at once") },
        Plan("delayed value", true) { box(1000) },
        Plan("delayed null", true) { null },
        Plan("delayed failure", true) { IllegalStateException("later") },
        Plan("delayed cancellation", true) { CancellationException("cancelled") },
    )

    private fun plansFor(name: String) = plans.filter { name == "fOrNull" || "null" !in it.label }

    // kotlinx.coroutines 없이 재개 스레드를 드러내는 단일 스레드 디스패처.
    private class Dispatcher : AbstractCoroutineContextElement(ContinuationInterceptor), ContinuationInterceptor {
        private val executor = Executors.newSingleThreadExecutor { Thread(it, "caller-dispatcher").apply { isDaemon = true } }
        val intercepted = AtomicInteger()
        val released = AtomicInteger()

        override fun <T> interceptContinuation(continuation: Continuation<T>): Continuation<T> {
            intercepted.incrementAndGet()
            return object : Continuation<T> {
                override val context: CoroutineContext get() = continuation.context
                override fun resumeWith(result: Result<T>) = executor.execute { continuation.resumeWith(result) }
            }
        }

        override fun releaseInterceptedContinuation(continuation: Continuation<*>) {
            released.incrementAndGet()
        }

        fun drain() {
            executor.submit(Runnable {}).get(1, TimeUnit.MINUTES)
        }

        fun close() {
            executor.shutdownNow()
        }
    }

    private class Tag : AbstractCoroutineContextElement(Tag) {
        companion object Key : CoroutineContext.Key<Tag>
    }

    private class Completion(override val context: CoroutineContext) : Continuation<Any?> {
        var result: Result<Any?>? = null
        var thread: String? = null
        override fun resumeWith(result: Result<Any?>) {
            thread = Thread.currentThread().name
            this.result = result
        }
    }

    private class Seen(val record: String, val frame: String)

    // name을 디스패처 위 코루틴에서 부르고 g와 호출자가 본 것을 기록함.
    private fun run(loader: ClassLoader, name: String, plan: Plan): Seen {
        val delivered = plan.delivered()
        library.lib("prepare", if (plan.delayed) emptyList<Any?>() else listOf(delivered))
        dispatcher.intercepted.set(0)
        dispatcher.released.set(0)
        val completion = Completion(tag + dispatcher)
        var caller: Continuation<*>? = null
        var returned: Any? = null
        val start: suspend () -> Any? = {
            suspendCoroutineUninterceptedOrReturn<Any?> { c ->
                caller = c
                returned = try { loader.call(name, c) } catch (e: InvocationTargetException) { throw e.targetException }
                returned
            }
        }
        start.startCoroutine(completion)
        dispatcher.drain()
        if (plan.delayed) {
            val resumer = library.lib("resumeLater", delivered.takeUnless { it is Throwable }, delivered as? Throwable) as Thread
            resumer.join(60_000)
            dispatcher.drain()
        }
        val (received, calledOn, log) = library.lib("observed") as List<*>
        val context = (received as Continuation<*>).context.fold(listOf<String>()) { names, element ->
            names + when { element === tag -> "tag"; element === dispatcher -> "dispatcher"; else -> "$element" }
        }
        val result = checkNotNull(completion.result) { "$name ${plan.label} did not complete" }
        val outcome = result.exceptionOrNull() ?: result.getOrNull()
        val record = "suspended=${returned === COROUTINE_SUSPENDED} received=${if (received === caller) "caller" else "frame"} " +
            "context=$context calledOn=$calledOn log=[$log] intercepted=${dispatcher.intercepted} released=${dispatcher.released} " +
            "resumedOn=${completion.thread} ${if (result.isFailure) "threw" else "returned"}=$outcome same=${outcome === delivered}"
        val frame = received as? CoroutineStackFrame
        val depth = generateSequence(frame) { it.callerFrame }.indexOfFirst { it === caller }
        return Seen(record, "${received.javaClass.name} at ${frame?.getStackTraceElement()}, caller $depth frame(s) up")
    }

    @Test
    fun `with its own mutant off, f hands the external callee the caller's continuation like the plain build`(@TempDir dir: File) {
        val plain = consumer(tailCalls, enabled = false)
        val (instrumented, ids) = instrument(dir)
        for ((name, own) in ids) {
            val unrelated = ids.values.single { it != own }
            for (active in listOf(NO_MUTANT, unrelated, own.replace(":app#", ":lib#"))) {
                activeMutant = active
                for (plan in plansFor(name)) {
                    val expected = run(plain, name, plan).record
                    assertTrue("received=caller" in expected && "resumedOn=caller-dispatcher" in expected, expected)
                    assertEquals(expected, run(instrumented, name, plan).record, "$name ${plan.label} with '$active'")
                }
            }
        }
    }

    @Test
    fun `with its own mutant on, f behaves like the direct source edit while the external callee resumes from its own thread`(
        @TempDir dir: File,
    ) {
        val edited = consumer(directEdit, enabled = false)
        val (instrumented, ids) = instrument(dir)
        val records = mutableListOf<String>()
        val frames = linkedSetOf<String>()
        for ((name, id) in ids) {
            for (plan in plansFor(name)) {
                activeMutant = NO_MUTANT
                val direct = run(edited, name, plan)
                assertTrue("resumedOn=caller-dispatcher" in direct.record, direct.record)
                activeMutant = id
                val mutant = run(instrumented, name, plan)
                assertEquals(direct.record, mutant.record, "$name ${plan.label}")
                records += "$name ${plan.label}: ${mutant.record}"
                frames += "$name: direct ${direct.frame} / mutant ${mutant.frame}"
            }
        }
        // 원본 수정도 g에 호출자가 아닌 f의 프레임을 넘김. 프레임 클래스는 원래 달라서 견주지 않고 남기기만 함.
        println((records + frames).joinToString("\n"))
    }
}
