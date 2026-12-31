package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext

class OperandEvaluationTest {
    @AfterEach
    fun reset() {
        activeMutant = NO_MUTANT
    }

    @Test
    fun `deeply nested comparisons still compile and each can be turned on`() {
        var expression = "a"
        repeat(12) { expression = "($expression == a)" }
        val loader = compile("fun nested(a: Boolean) = $expression")

        assertEquals(true, loader.call("nested", true))
        // 안쪽부터 번호를 매김.
        activeMutant = "#0"
        assertEquals(false, loader.call("nested", true))
        activeMutant = "#11"
        assertEquals(false, loader.call("nested", true))
    }

    @Test
    fun `a null Java receiver of arithmetic or negation fails as in Kotlin`() {
        val source = """
            import dev.mutakt.compiler.JavaReceivers
            fun plus(missing: Boolean) = JavaReceivers.boxed(missing) + 1
            fun not(missing: Boolean) = !JavaReceivers.flag(missing)
        """.trimIndent()
        // Kotlin은 받는 쪽을 검사하지 않고 바로 풀어서, NPE 메시지가 `intValue()`·`booleanValue()` 호출을 가리킴.
        fun failure(loader: ClassLoader, name: String) =
            (runCatching { loader.call(name, true) }.exceptionOrNull() as java.lang.reflect.InvocationTargetException).targetException
                .let { "${it.javaClass.simpleName}: ${it.message}" }
        val regular = compile(source, enabled = false)
        val loader = compile(source)
        for (name in listOf("plus", "not")) {
            assertEquals(failure(regular, name), failure(loader, name), name)
        }
    }

    @Test
    fun `operands are evaluated once and in order`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(
            """
            val log = StringBuilder()
            fun left(): Int { log.append("L"); return 1 }
            fun right(): Int { log.append("R"); return 2 }
            fun compare(): String { log.clear(); val result = left() < right(); return log.toString() + result }
            fun sameVariable(): Boolean { var x = 1; return x == x++ }
            """,
            catalog,
        )
        // `left`·`right`의 Int 반환, `compare`의 비교 둘, `sameVariable`의 `==`와 Boolean 반환 둘 순서임.
        val mutants = MutantCatalog.read(catalog)
        assertEquals(
            listOf("ZeroReturn", "ZeroReturn", "NegateComparison", "ConditionalBoundary", "NegateEquality", "TrueReturn", "FalseReturn"),
            mutants.map { it.operator },
        )

        assertEquals("LRtrue", loader.call("compare"))
        assertEquals(true, loader.call("sameVariable"))
        activeMutant = mutants[2].id
        assertEquals("LRfalse", loader.call("compare"))
        activeMutant = mutants[4].id
        assertEquals(false, loader.call("sameVariable"))
    }

    @Test
    fun `a null Java Integer throws before the right operand runs`() {
        // 설정하지 않은 시스템 프로퍼티라 `Integer.getInteger`가 null을 돌려줌.
        val loader = compile(
            """
            val log = StringBuilder()
            fun right(): Int { log.append("R"); return 1 }
            fun compare(): String {
                val result = try {
                    Integer.getInteger("mutakt.unset") < right()
                } catch (e: NullPointerException) {
                    "NPE"
                }
                return log.toString() + result
            }
            fun equal() = Integer.getInteger("mutakt.unset") == right()
            """,
        )

        // 평소 빌드처럼 왼쪽 값을 `int`로 풀 때 NPE가 남. 오른쪽은 돌지 않음.
        assertEquals("NPE", loader.call("compare"))
        // `==`는 널도 받는 비교라 NPE 없이 false임. 고치기 전에도 통과하는 검사로, `==`의 피연산자는 풀지 않게 지킴.
        assertEquals(false, loader.call("equal"))
    }

    @Test
    fun `a null from a Java @NotNull Double or Float throws before the right operand of == runs`() {
        val loader = compile(
            """
            import dev.mutakt.compiler.JavaNumbers
            val log = StringBuilder()
            fun rightDouble(): Double { log.append("R"); return 1.0 }
            fun rightFloat(): Float { log.append("R"); return 1f }
            fun observe(compare: () -> Boolean): String {
                log.clear()
                val result = try { compare() } catch (e: NullPointerException) { "NPE" }
                return log.toString() + result
            }
            fun doubleEqual() = observe { JavaNumbers.lyingNotNullDouble() == rightDouble() }
            fun floatNotEqual() = observe { JavaNumbers.lyingNotNullFloat() != rightFloat() }
            fun nullableEqual(x: Double?) = observe { x == rightDouble() }
            """,
        )

        // 실수 `==`도 평소 빌드는 왼쪽 값을 계산 직후 `double`·`float`로 풀어 거기서 NPE가 남. 오른쪽은 돌지 않음.
        assertEquals("NPE", loader.call("doubleEqual"))
        assertEquals("NPE", loader.call("floatNotEqual"))
        // 널일 수 있는 값은 평소 빌드도 풀지 않아 NPE 없이 false임. 고치기 전에도 통과하는 검사로, 풀지 않게 지킴.
        assertEquals("Rfalse", loader.call("nullableEqual", null))
    }

    @Test
    fun negatingANonNullJavaBooleanKeepsItsBooleanValue(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val loader = compile("""
            import dev.mutakt.compiler.JavaReceivers
            fun flip(value: Boolean) = !JavaReceivers.boxedFlag(value)
        """.trimIndent(), catalog)
        fun results() = listOf(loader.call("flip", true), loader.call("flip", false))
        assertEquals(listOf(false, true), results())
        activeMutant = MutantCatalog.read(catalog).single { it.operator == "RemoveBooleanNegation" }.id
        assertEquals(listOf(true, false), results())
    }

    @Test
    fun aDynamicAnyKeyDoesNotForceUnboxingOfAFloatingSubject(@TempDir dir: File) {
        val source = """
            import dev.mutakt.compiler.JavaNumbers
            fun doubleKey(key: Any) = when (JavaNumbers.lyingNotNullDouble()) { key -> "on"; else -> "off" }
            fun floatKey(key: Any) = when (JavaNumbers.lyingNotNullFloat()) { key -> "on"; else -> "off" }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val plain = compile(source, enabled = false)
        val loader = compile(source, catalog)
        val sites = MutantCatalog.read(catalog).filter { it.operator == "NegateEquality" }
        for ((name, key) in listOf("doubleKey" to 1.0, "floatKey" to 1f)) {
            activeMutant = NO_MUTANT
            assertEquals("off", plain.call(name, key))
            assertEquals("off", loader.call(name, key))
            activeMutant = sites.single { "fun $name(" in source.lines()[it.line - 1] }.id
            assertEquals("on", loader.call(name, key))
        }
    }

    @Test
    fun `a null Java @NotNull Double or Float subject of when throws before a branch value runs`() {
        val loader = compile(
            """
            import dev.mutakt.compiler.JavaNumbers
            val log = StringBuilder()
            fun branchDouble(): Double { log.append("B"); return 1.0 }
            fun branchFloat(): Float { log.append("B"); return 1f }
            fun observe(classify: () -> String): String {
                log.clear()
                val result = try { classify() } catch (e: NullPointerException) { "NPE" }
                return log.toString() + result
            }
            fun doubleSubject() = observe { when (JavaNumbers.lyingNotNullDouble()) { branchDouble() -> "on"; else -> "off" } }
            fun floatSubject() = observe { when (JavaNumbers.lyingNotNullFloat()) { branchFloat() -> "on"; else -> "off" } }
            """,
        )

        // 평소 빌드는 대상을 `double`·`float`로 풀 때 NPE가 남. 분기 값은 계산하지 않음.
        assertEquals("NPE", loader.call("doubleSubject"))
        assertEquals("NPE", loader.call("floatSubject"))
    }

    @Test
    fun `comparisons work wherever they can appear`() {
        val loader = compile(
            """
            fun withDefault(x: Int, p: Boolean = x > 0) = p
            fun inLambda(xs: List<Int>) = xs.count { it > 1 }
            fun nonLocalReturn(xs: List<Int>): Boolean = xs.map { if (it < 0) return false; it }.size > 1
            fun whenSubject(x: Int) = when (x) { 1 -> "one"; else -> "other" }
            fun nullCheck(s: String?) = s == null
            fun smartCast(x: Any) = x is Int && x > 0
            fun tryOperand(x: Int) = (try { x } finally { }) > 0
            val getter: Boolean get() = "a" < "b"
            suspend fun value() = 1
            suspend fun suspending() = value() < value()
            """,
        )
        val continuation = object : Continuation<Any?> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<Any?>) = Unit
        }

        // 기본 인자가 든 함수는 `withDefault${'$'}default`로 컴파일됨. 마스크 2는 두 번째 인자를 기본값으로 둔다는 뜻임.
        assertEquals(true, loader.call("withDefault\$default", 5, false, 2, null))
        assertEquals(2, loader.call("inLambda", listOf(1, 2, 3)))
        assertEquals(false, loader.call("nonLocalReturn", listOf(1, -1)))
        assertEquals("one", loader.call("whenSubject", 1))
        assertEquals(true, loader.call("nullCheck", null))
        assertEquals(true, loader.call("smartCast", 1))
        assertEquals(true, loader.call("tryOperand", 1))
        assertEquals(true, loader.call("getGetter"))
        assertEquals(false, loader.call("suspending", continuation))
        activeMutant = "#0"
        assertEquals(false, loader.call("withDefault\$default", 5, false, 2, null))
    }
}
