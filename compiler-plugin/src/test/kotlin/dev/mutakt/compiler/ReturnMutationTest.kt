package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

class ReturnMutationTest {
    @TempDir lateinit var temp: File
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    /** [source]를 컴파일하고, 함수 이름마다 그 줄의 반환값 변이체를 연산자 이름으로 찾게 해 줌. */
    private class Compiled(val source: String, val loader: ClassLoader, val mutants: List<Mutant>) {
        fun line(name: String) = source.lines().indexOfFirst { Regex("""(fun (<[^>]*> )?$name\(|val $name:)""") in it }
            .also { check(it >= 0) { "no declaration of $name" } } + 1
        fun returns(name: String) = mutants.filter { it.line == line(name) && it.operator.endsWith("Return") }
        fun id(name: String, operator: String) = returns(name).single { it.operator == operator }.id
        fun call(name: String, vararg args: Any?) = loader.call(name, *args)
    }

    private fun compileReturns(source: String): Compiled {
        val catalog = File(temp, "mutants-${System.nanoTime()}.tsv")
        val loader = compile(source, catalog)
        return Compiled(source, loader, MutantCatalog.read(catalog))
    }

    @Test
    fun `boolean returns become true and false after the original value is computed once`() {
        val code = compileReturns("""
            val log = StringBuilder()
            fun flag(b: Boolean): Boolean { log.append("f"); return b }
            fun observe(b: Boolean): String { log.clear(); val r = flag(b); return "${'$'}log${'$'}r" }
            fun fail(b: Boolean): Boolean = if (b) throw IllegalStateException("thrown") else b
            fun failing(b: Boolean): Any = try { fail(b) } catch (e: IllegalStateException) { e.message!! }
            fun yes() = true
            fun no(): Boolean { return false }
        """)
        assertEquals(listOf("TrueReturn", "FalseReturn"), code.returns("flag").map { it.operator })
        // 반환할 값이 상수면 같은 상수로 바꾸는 변이체는 늘 같아 만들지 않음.
        assertEquals(listOf("FalseReturn"), code.returns("yes").map { it.operator })
        assertEquals(listOf("TrueReturn"), code.returns("no").map { it.operator })
        // 같은 반환에서는 TrueReturn이 FalseReturn보다 먼저 번호를 받음.
        val ids = code.returns("flag").map { it.id.removePrefix("#").toInt() }
        assertEquals(ids.sorted(), ids)

        assertEquals(listOf("ffalse", "ftrue"), listOf(false, true).map { code.call("observe", it) })
        activeMutant = code.id("flag", "TrueReturn")
        assertEquals(listOf("ftrue", "ftrue"), listOf(false, true).map { code.call("observe", it) })
        activeMutant = code.id("flag", "FalseReturn")
        assertEquals(listOf("ffalse", "ffalse"), listOf(false, true).map { code.call("observe", it) })
        for (operator in listOf("TrueReturn", "FalseReturn")) {
            activeMutant = code.id("fail", operator)
            assertEquals("thrown", code.call("failing", true))
            assertEquals(operator == "TrueReturn", code.call("failing", false))
        }
        activeMutant = code.id("yes", "FalseReturn")
        assertEquals(false, code.call("yes"))
        activeMutant = code.id("no", "TrueReturn")
        assertEquals(true, code.call("no"))
    }

    @Test
    fun `signed numbers return their zero and constant zeros are not mutated`() {
        val code = compileReturns("""
            fun b(x: Byte): Byte = x
            fun s(x: Short): Short = x
            fun i(x: Int): Int = x
            fun l(x: Long): Long = x
            fun f(x: Float): Float = x
            fun d(x: Double): Double = x
            fun negativeZero(): Double = -0.0
            fun zeroByte(): Byte = 0
            fun zeroShort(): Short = 0
            fun zeroInt(): Int = 0
            fun zeroLong(): Long = 0
            fun zeroFloat(): Float = 0f
            fun zeroDouble(): Double = 0.0
            fun char(): Char = 'a'
            fun unsigned(): UInt = 1u
            fun text(): String = "a"
        """)
        val values = mapOf<String, Any>("b" to 7.toByte(), "s" to 7.toShort(), "i" to 7, "l" to 7L, "f" to 7f, "d" to 7.0)
        val zeros = mapOf<String, Any>("b" to 0.toByte(), "s" to 0.toShort(), "i" to 0, "l" to 0L, "f" to 0f, "d" to 0.0)
        for ((name, value) in values) {
            assertEquals(listOf("ZeroReturn"), code.returns(name).map { it.operator }, name)
            activeMutant = NO_MUTANT
            assertEquals(value, code.call(name, value))
            activeMutant = code.id(name, "ZeroReturn")
            assertEquals(zeros.getValue(name), code.call(name, value))
        }
        for (name in listOf("zeroByte", "zeroShort", "zeroInt", "zeroLong", "zeroFloat", "zeroDouble", "char", "unsigned", "text")) {
            assertEquals(emptyList<Mutant>(), code.returns(name), name)
        }
        // -0.0은 0.0과 `1 / x`의 부호로 구별되어 변이함.
        activeMutant = NO_MUTANT
        assertEquals(Double.NEGATIVE_INFINITY, 1 / (code.call("negativeZero") as Double))
        activeMutant = code.id("negativeZero", "ZeroReturn")
        assertEquals(Double.POSITIVE_INFINITY, 1 / (code.call("negativeZero") as Double))
    }

    @Test
    fun `only types declared nullable return null`() {
        val code = compileReturns("""
            fun text(s: String?): String? = s
            fun boxed(i: Int): Int? = i
            fun flag(b: Boolean): Boolean? = b
            fun <T> nullableGeneric(t: T): T? = t
            fun <T> generic(t: T): T = t
            fun <T : Any> bounded(t: T): T = t
            fun alwaysNull(): String? = null
            fun nullOnly(x: Nothing?): String? = x
            fun nonNull(): String = "a"
            fun list(): List<Int> = listOf(1)
        """)
        for (name in listOf("text", "boxed", "flag", "nullableGeneric")) {
            assertEquals(listOf("NullReturn"), code.returns(name).map { it.operator }, name)
        }
        for (name in listOf("generic", "bounded", "alwaysNull", "nullOnly", "nonNull", "list")) {
            assertEquals(emptyList<Mutant>(), code.returns(name), name)
        }
        assertEquals(3, code.call("boxed", 3))
        activeMutant = code.id("boxed", "NullReturn")
        assertEquals(null, code.call("boxed", 3))
        activeMutant = code.id("nullableGeneric", "NullReturn")
        assertEquals(null, code.call("nullableGeneric", "x"))
    }

    @Test
    fun `unit nothing constructors generated members accessors and lambdas keep their returns`() {
        val code = compileReturns("""
            var ready = true
            fun unit() { ready = true }
            fun nothing(): Nothing = throw IllegalStateException()
            class Box(val flag: Boolean) { init { require(flag || !flag) } }
            data class Data(val a: Int)
            val stored: Boolean = true
            val computed: Boolean get() = ready
            fun lambda(xs: List<Int>) = xs.filter { it != 0 }.size
            fun labeled(xs: List<Int>) = xs.map { if (it == 1) return@map 5; 6 }.sum()
            fun anonymous(xs: List<Int>) = xs.count(fun(x: Int): Boolean { return x != 0 })
        """)
        // 반환값 변이체는 `fun`으로 쓴 함수(익명 함수 포함)와 접근자의 반환에만 생김. 람다의 마지막 식과 `return@map`은
        // 바꾸지 않아 `lambda`·`labeled`는 바깥 함수의 반환(Int)만 바뀜. 익명 함수는 `return x != 0`도 바뀜.
        val returns = code.mutants.filter { it.operator.endsWith("Return") }
        assertEquals(
            listOf("computed" to "TrueReturn", "computed" to "FalseReturn", "lambda" to "ZeroReturn",
                "labeled" to "ZeroReturn", "anonymous" to "TrueReturn", "anonymous" to "FalseReturn",
                "anonymous" to "ZeroReturn"),
            returns.map { mutant -> listOf("computed", "lambda", "labeled", "anonymous").single { code.line(it) == mutant.line } to mutant.operator },
        )
        activeMutant = code.id("computed", "FalseReturn")
        assertEquals(false, code.loader.loadClass("SourceKt").getMethod("getComputed").invoke(null))
    }

    @Test
    fun `non local returns from inline lambdas mutate the enclosing function result`() {
        val code = compileReturns("""
            val log = StringBuilder()
            fun firstFlag(xs: List<Boolean>): Boolean { log.clear(); xs.forEach { log.append("x"); if (it) return it }; return false }
            fun observe(xs: List<Boolean>): String { val r = firstFlag(xs); return "${'$'}log${'$'}r" }
            inline fun twice(x: Int): Int { return x + x }
            fun callsInline(x: Int): Int = twice(x)
        """)
        // `return it`(TrueReturn·FalseReturn)과 마지막 `return false`(TrueReturn)가 모두 `firstFlag`의 반환임.
        assertEquals(listOf("TrueReturn", "FalseReturn", "TrueReturn"), code.returns("firstFlag").map { it.operator })
        val (nonLocalTrue, nonLocalFalse, finalTrue) = code.returns("firstFlag").map { it.id }
        val input = listOf(false, true, false)
        assertEquals("xxtrue", code.call("observe", input))
        activeMutant = nonLocalFalse
        // 부작용은 남고 바깥 함수가 바뀐 값을 돌려줌. 남은 원소는 원래처럼 돌지 않음.
        assertEquals("xxfalse", code.call("observe", input))
        activeMutant = nonLocalTrue
        assertEquals("xxtrue", code.call("observe", input))
        activeMutant = finalTrue
        assertEquals("xxxtrue", code.call("observe", listOf(false, false, false)))

        // inline 함수의 반환은 부른 쪽에 펼쳐져도 같은 변이체로 바뀜.
        activeMutant = NO_MUTANT
        assertEquals(6, code.call("callsInline", 3))
        activeMutant = code.id("twice", "ZeroReturn")
        assertEquals(0, code.call("callsInline", 3))
        assertEquals(0, code.call("twice", 3))
    }

    @Test
    fun `suspend functions keep suspension and return the replaced value`() {
        val code = compileReturns("""
            import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
            import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
            import kotlin.coroutines.resume
            val log = StringBuilder()
            suspend fun pause(x: Int): Int = suspendCoroutineUninterceptedOrReturn { log.append("p"); it.resume(x); COROUTINE_SUSPENDED }
            suspend fun compute(x: Int): Int { val y = pause(x); log.append("c"); return y }
        """)
        assertEquals(listOf("ZeroReturn"), code.returns("compute").map { it.operator })
        assertEquals(listOf("ZeroReturn"), code.returns("pause").map { it.operator })
        var resumed: Any? = null
        val continuation = object : Continuation<Any?> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<Any?>) { resumed = result.getOrThrow() }
        }
        /** `compute(4)`를 돌려 결과와 남은 기록. 중단했으면 이어서 받은 값을 씀. */
        fun run(): String {
            resumed = null
            val log = code.loader.loadClass("SourceKt").getMethod("getLog").invoke(null) as StringBuilder
            log.clear()
            val returned = code.call("compute", 4, continuation)
            return "$log${if (returned === COROUTINE_SUSPENDED) resumed else returned}"
        }
        assertEquals("pc4", run())
        activeMutant = code.id("compute", "ZeroReturn")
        assertEquals("pc0", run())
        // 중단 표시를 확인한 다음 이어받은 값을 바꿈. 바꾼 값이 중단 표시를 덮지 않음.
        activeMutant = code.id("pause", "ZeroReturn")
        assertEquals("pc0", run())
    }

    @Test
    fun `platform values still fail to unbox before the replacement`() {
        val code = compileReturns("""
            import dev.mutakt.compiler.JavaBooleans
            import dev.mutakt.compiler.JavaNumbers
            fun platform(): Boolean = JavaBooleans.missing()
            fun lying(): Double = JavaNumbers.lyingNotNullDouble()
            fun safe(name: String): Any = try { if (name == "p") platform() else lying() } catch (e: NullPointerException) { "NPE" }
        """)
        for (id in listOf(NO_MUTANT) + code.returns("platform").map { it.id } + code.returns("lying").map { it.id }) {
            activeMutant = id
            assertEquals("NPE", code.call("safe", "p"), id)
            assertEquals("NPE", code.call("safe", "l"), id)
        }
    }

    @Test
    fun `tailrec functions keep their tail calls and get no return mutants`() {
        // 반환값을 임시 변수에 담으면 재귀 호출이 꼬리 위치를 벗어나 루프로 바뀌지 않음. 변이체가 꺼져 있어도 깊은 재귀가
        // StackOverflowError로 끝나 기준 실행부터 실패함.
        val code = compileReturns("""
            tailrec fun sum(n: Long, acc: Long = 0): Long = if (n == 0L) acc else sum(n - 1, acc + n)
            fun deep(): Long = sum(1_000_000)
        """)
        assertEquals(500_000_500_000L, code.call("deep"))
        assertEquals(emptyList<Mutant>(), code.returns("sum"))
    }

    @Test
    fun `nullable return types keep the boxed value when no mutant is active`() {
        // 반환 타입이 nullable이고 식 타입이 원시 Int여도 변이체가 꺼져 있으면 값을 풀었다 다시 감싸지 않아야 함.
        // 다시 감싸면 128 이상 Integer의 동일성이 바뀌고, 힙 오염으로 들어온 null은 NPE가 됨.
        val code = compileReturns("""
            import dev.mutakt.compiler.JavaNumbers
            fun anyOf(xs: List<Int>): Any? = xs[0]
            fun nullableOf(xs: List<Int>): Int? = xs[0]
            fun boxedLying(): Double? = JavaNumbers.lyingNotNullDouble()
        """)
        // 변이체가 아예 없어서 아래 검사가 헛돌지 않게 함.
        assertEquals(listOf("NullReturn"), code.returns("anyOf").map { it.operator })
        assertEquals(listOf("NullReturn"), code.returns("nullableOf").map { it.operator })
        val boxed = java.lang.Integer::class.java.getConstructor(Int::class.javaPrimitiveType).newInstance(1000)
        @Suppress("UNCHECKED_CAST")
        val polluted = listOf<Int?>(null) as List<Int>
        activeMutant = NO_MUTANT
        assertSame(boxed, code.call("anyOf", listOf(boxed)), "anyOf")
        assertSame(boxed, code.call("nullableOf", listOf(boxed)), "nullableOf")
        assertNull(code.call("anyOf", polluted), "anyOf null")
        assertNull(code.call("nullableOf", polluted), "nullableOf null")
        // Java가 `@NotNull`이라 해 놓고 null을 돌려줘도 반환 타입이 nullable이면 기준 실행은 null을 그대로 돌려줌.
        assertNull(code.call("boxedLying"), "boxedLying")
    }

    @Test
    fun `an expression body return points at the start of its receiver chain`() {
        val source = """
            fun count(xs: List<Int>): Int =
                xs.asSequence()
                    .filter { it > 0 }
                    .count()
            fun has(xs: List<Int>): Boolean = xs
                .any { it > 5 }
            fun nameOf(x: Any?): String? = x
                ?.toString()
            val List<Int>.total: Int get() = this
                .sum()
            fun explicit(xs: List<Int>): Int {
                return xs
                    .size
            }
            fun plusOne(a: Int): Int = a
                .plus(1)
        """.trimIndent()
        val catalog = File(temp, "chain.tsv")
        compile(source, catalog)
        val returns = MutantCatalog.read(catalog).filter { it.operator.endsWith("Return") }
        // 식 본문은 식이 시작하는 자리, `return`은 그 키워드 자리임. 안쪽 변이가 피연산자를 바꾸기 전의 자리임.
        assertEquals(
            listOf("ZeroReturn 2:5", "TrueReturn 5:35", "FalseReturn 5:35", "NullReturn 7:32", "ZeroReturn 9:34", "ZeroReturn 12:5",
                "ZeroReturn 15:28"),
            returns.map { "${it.operator} ${it.line}:${it.column}" },
        )
    }
}
