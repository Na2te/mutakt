package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.InvocationTargetException

/**
 * 앞 문장이 끝나지 않아(Nothing 호출, finally를 거친 return, 반복문 안의 return) 뒤 본문에 닿을 수 없을 때만 그 본문의
 * 변이체를 카탈로그에서 빼는지 봄. 같은 모양인데 뒤 본문에 닿을 수 있는 짝(live)은 그대로 남아야 함.
 *
 * 함수마다 `// #이름` 줄은 앞 조건(guard)이고 `// @이름` 줄은 뒤 본문의 `x == 7`임. 뒤 본문이 죽었다는 표시는 그 줄의
 * NegateEquality가 없는 것임.
 */
class CompletionReachabilityTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    @Test
    fun `a comparison in finally preserves a reachable edit after a separate early return`(@TempDir dir: File) {
        val source = """
            fun next(value: Int, minimum: Int): Int {
                try {
                    if (value == 0) return 0
                } finally {
                    if (value < minimum) return minimum
                }
                if (value == 0) return value - 10
                if (value < minimum) return value * 10
                return value + 1
            }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val actual = compile(source, catalog)
        val arithmetic = MutantCatalog.read(catalog).filter { it.operator == "ReplaceArithmetic" }
        assertEquals(listOf(9), arithmetic.map { it.line })
        val inputs = listOf(0 to 2, 0 to -1, 3 to 4, 5 to 5, 7 to 5)
        fun ClassLoader.results() = inputs.map { (value, minimum) -> call("next", value, minimum) }
        assertEquals(listOf(2, 0, 4, 6, 8), actual.results())
        val edited = compile(source.replace("value + 1", "value - 1"), enabled = false)
        activeMutant = arithmetic.single().id
        assertEquals(edited.results(), actual.results())
    }

    private val source = """
        @Suppress("mutakt") fun fail(): Nothing = throw IllegalStateException("fail")
        @Suppress("mutakt") fun touch() {}
        @Suppress("mutakt") fun other(x: Int) = 10 - x
        @Suppress("mutakt") fun absorb(n: Int) {}
        @Suppress("mutakt") fun defer(block: () -> Unit) {}
        @Suppress("mutakt") fun consume(value: Any?) {}
        @Suppress("mutakt") fun many(vararg n: Int) {}
        @Suppress("mutakt") class Box(@JvmField var x: Int)

        fun nothingDead(x: Int, y: Int): String {
            if (x < y) fail() // #nothingDead
            if (x < y) return if (x == 7) "TAG" else "dead" // @nothingDead
            return "ge"
        }
        fun finallyDead(x: Int, y: Int): String {
            try { if (x < y) return "less" } finally { touch() } // #finallyDead
            if (x < y) return if (x == 7) "TAG" else "dead" // @finallyDead
            return "ge"
        }
        fun loopDead(x: Int, y: Int): String {
            while (x < y) return "less" // #loopDead
            if (x < y) return if (x == 7) "TAG" else "dead" // @loopDead
            return "ge"
        }
        fun doWhileDead(x: Int, y: Int): String {
            do { if (x < y) return "less" } while (false) // #doWhileDead
            if (x < y) return if (x == 7) "TAG" else "dead" // @doWhileDead
            return "ge"
        }
        // break나 return으로만 본문을 나가서 조건 `x == 7`에 닿을 수 없음.
        fun doBreakDead(x: Int, y: Int): String {
            var n = 0
            do {
                if (x < y) break
                return "body"
            } while (n++ < 1 && x == 7) // @doBreakDead
            return "end" + n
        }

        // 같은 모양이어도 뒤 조건이 앞 조건과 달라서 닿을 수 있는 짝.
        fun nothingLive(x: Int, y: Int): String {
            if (x > y) fail()
            if (x < y) return if (x == 7) "TAG" else "dead" // @nothingLive
            return "ge"
        }
        fun finallyLive(x: Int, y: Int): String {
            try { if (x > y) return "greater" } finally { touch() }
            if (x < y) return if (x == 7) "TAG" else "dead" // @finallyLive
            return "ge"
        }
        fun rangeAfterFinally(x: Int, y: Int): String {
            try { if (x >= y) return "greater or equal" } finally { if (x < 0) return "negative" }
            return if (x == 7) "TAG" else "other" // @rangeAfterFinally
        }
        fun loopLive(x: Int, y: Int): String {
            while (x > y) return "greater"
            if (x < y) return if (x == 7) "TAG" else "dead" // @loopLive
            return "ge"
        }
        fun doWhileLive(x: Int, y: Int): String {
            do { if (x > y) return "greater" } while (false)
            if (x < y) return if (x == 7) "TAG" else "dead" // @doWhileLive
            return "ge"
        }
        // catch가 예외를 삼키면 흐름이 이어져 x < y로 닿을 수 있음.
        fun catchLive(x: Int, y: Int): String {
            try { if (x < y) fail() } catch (e: IllegalStateException) { }
            if (x < y) return if (x == 7) "TAG" else "dead" // @catchLive
            return "ge"
        }
        // finally가 던져도 바깥 catch가 삼키면 흐름이 이어짐.
        fun finallyThrowsLive(x: Int, y: Int): String {
            try { try { if (x < y) return "less" } finally { throw IllegalStateException("f") } } catch (e: IllegalStateException) { }
            if (x < y) return if (x == 7) "TAG" else "dead" // @finallyThrowsLive
            return "ge"
        }
        fun breakLive(x: Int, y: Int): String {
            outer@ for (i in 0..1) { for (j in 0..1) { if (x < y) break@outer } }
            if (x < y) return if (x == 7) "TAG" else "dead" // @breakLive
            return "ge"
        }
        fun continueLive(x: Int, y: Int): String {
            outer@ for (i in 0..1) { for (j in 0..1) { if (x < y) continue@outer } }
            if (x < y) return if (x == 7) "TAG" else "dead" // @continueLive
            return "ge"
        }
        // 값이 바뀐 변수와 앞 조건 뒤에 새로 만든 지역 변수는 앞 조건을 이어받지 않음.
        fun mutableLive(x: Int, y: Int): String {
            var v = x
            if (v < y) fail()
            v = other(x)
            if (v < y) return if (x == 7) "TAG" else "dead" // @mutableLive
            return "ge"
        }
        fun freshLive(x: Int, y: Int): String {
            if (x < y) fail()
            val w = other(x)
            if (w < y) return if (x == 7) "TAG" else "dead" // @freshLive
            return "ge"
        }
        // continue는 조건으로 가서 조건에 닿음.
        fun doContinueLive(x: Int, y: Int): String {
            var n = 0
            do {
                if (x < y) continue
                return "body"
            } while (n++ < 1 && x == 7) // @doContinueLive
            return "end" + n
        }

        // 호출은 앞에서부터 인자를 모두 평가해야 끝남. 끝나지 않는 인자(수신자 포함) 뒤로는 닿을 수 없음.
        fun eagerArgument(x: Int, y: Int): String {
            if (x < y) absorb(fail()) // #eagerArgument
            if (x < y) return if (x == 7) "TAG" else "dead" // @eagerArgument
            return "ge"
        }
        fun eagerReceiver(x: Int, y: Int): String {
            if (x < y) fail().toString() // #eagerReceiver
            if (x < y) return if (x == 7) "TAG" else "dead" // @eagerReceiver
            return "ge"
        }
        // finally가 break를 return으로 덮으면 반복문 뒤로 나갈 수 없음.
        fun escapingBreak(x: Int, y: Int): String {
            while (true) {
                try { if (x < y) break else return "a" } finally { if (x < y) return "b" } // #escapingBreak
            }
            return if (x == 7) "TAG" else "dead" // @escapingBreak
        }
        fun caughtBreakDead(x: Int, y: Int): String {
            while (true) {
                try { fail() } catch (e: IllegalStateException) { if (x < y) break else return "a" } finally { if (x < y) return "b" }
            }
            return if (x == 7) "TAG" else "dead" // @caughtBreakDead
        }
        // break와 continue가 모두 finally의 return에 덮임.
        fun competingDead(x: Int, y: Int): String {
            while (true) {
                try { if (x < y) continue else break } finally { return "r" }
            }
            return if (x == 7) "TAG" else "dead" // @competingDead
        }
        fun constantFinallyDead(x: Int, y: Int): String {
            while (true) {
                try { if (x < y) break else return "a" } finally { if (true) return "t" }
            }
            return if (x == 7) "TAG" else "dead" // @constantFinallyDead
        }

        // finally가 끝나는 값에서는 break가 반복문 뒤로 나감.
        fun normalCleanup(x: Int, y: Int): String {
            while (true) {
                try { if (x < y) break else return "a" } finally { if (x > y) return "b" }
            }
            return if (x == 7) "TAG" else "dead" // @normalCleanup
        }
        // continue는 덮여도 break는 x >= y에서 finally를 지나 나감.
        fun competingLive(x: Int, y: Int): String {
            while (true) {
                try { if (x < y) continue else break } finally { if (x < y) return "c" }
            }
            return if (x == 7) "TAG" else "dead" // @competingLive
        }
        fun caughtBreakLive(x: Int, y: Int): String {
            while (true) {
                try { fail() } catch (e: IllegalStateException) { if (x < y) break else return "a" } finally { if (x > y) return "b" }
            }
            return if (x == 7) "TAG" else "dead" // @caughtBreakLive
        }
        // finally가 읽는 변수는 값이 바뀔 수 있어 그 조건으로 break를 막을 수 없음.
        fun mutableFinallyLive(x: Int, y: Int): String {
            var v = 0
            while (true) {
                try { v = y + 5; if (x < y) break else return "a" } finally { if (v < y) return "b" }
            }
            return if (x == 7) "TAG" else "dead" // @mutableFinallyLive
        }
        // 람다는 호출 시점에 평가되지 않아 그 안의 Nothing이 호출을 끝내지 못하게 하지 않음.
        fun deferredLive(x: Int, y: Int): String {
            if (x < y) defer { fail() }
            if (x < y) return if (x == 7) "TAG" else "dead" // @deferredLive
            return "ge"
        }

        // 할당의 값, 문자열 템플릿, vararg와 spread, 바인딩한 참조의 수신자도 평가되어야 문장이 끝남.
        fun setLocal(x: Int, y: Int): String {
            var v = 1
            if (x < y) v = fail() // #setLocal
            if (x < y) return if (x == 7) "TAG" else "dead" // @setLocal
            return "ge" + v
        }
        fun setField(x: Int, y: Int): String {
            val b = Box(1)
            if (x < y) b.x = fail() // #setField
            if (x < y) return if (x == 7) "TAG" else "dead" // @setField
            return "ge" + b.x
        }
        fun stringArg(x: Int, y: Int): String {
            if (x < y) consume("value ${'$'}{fail()}") // #stringArg
            if (x < y) return if (x == 7) "TAG" else "dead" // @stringArg
            return "ge"
        }
        fun varargs(x: Int, y: Int): String {
            if (x < y) many(1, fail(), x + 7) // #varargs
            if (x < y) return if (x == 7) "TAG" else "dead" // @varargs
            return "ge"
        }
        fun spreadArg(x: Int, y: Int): String {
            if (x < y) many(*intArrayOf(1, fail())) // #spreadArg
            if (x < y) return if (x == 7) "TAG" else "dead" // @spreadArg
            return "ge"
        }
        fun boundReference(x: Int, y: Int): String {
            if (x < y) consume(fail().toString()::length) // #boundReference
            if (x < y) return if (x == 7) "TAG" else "dead" // @boundReference
            return "ge"
        }
        // finally가 끝나지 못하면 break도 나가지 못함. 끝날 수 있으면(live) break가 반복문 뒤로 나감.
        fun finallyArgDead(x: Int, y: Int): String {
            while (true) {
                try { if (x < y) break else return "a" } finally { many(fail()) }
            }
            return if (x == 7) "TAG" else "dead" // @finallyArgDead
        }
        fun finallyArgLive(x: Int, y: Int): String {
            while (true) {
                try { if (x < y) break else return "a" } finally { if (x > y) many(fail()) }
            }
            return if (x == 7) "TAG" else "dead" // @finallyArgLive
        }
        // break로 나가는 값(x < y)만 반복문 뒤에 닿으므로 x >= y 본문은 죽고, 반대쪽은 살아 있음.
        fun loopExitDead(x: Int, y: Int): String {
            while (true) { if (x < y) break; consume("v ${'$'}{fail()}") }
            if (x >= y) return if (x == 7) "TAG" else "dead" // @loopExitDead
            return "lt"
        }
        fun loopExitLive(x: Int, y: Int): String {
            while (true) { if (x < y) consume("v ${'$'}{fail()}") else break }
            return if (x == 7) "TAG" else "dead" // @loopExitLive
        }

        // 호출 시점에 평가되지 않는 람다·지역 함수와, 인자 안의 조건식 속 Nothing은 문장을 끝내지 못하게 하지 않음.
        fun lazyLive(x: Int, y: Int): String {
            if (x < y) consume(lazy { fail() })
            if (x < y) return if (x == 7) "TAG" else "dead" // @lazyLive
            return "ge"
        }
        fun declLive(x: Int, y: Int): String {
            if (x < y) { fun later(): Nothing = fail() }
            if (x < y) return if (x == 7) "TAG" else "dead" // @declLive
            return "ge"
        }
        fun conditionalArgLive(x: Int, y: Int): String {
            if (x < y) many(1, if (x > y) fail() else 2)
            if (x < y) return if (x == 7) "TAG" else "dead" // @conditionalArgLive
            return "ge"
        }
        fun guardConditionDead(x: Int, y: Int): String {
            if (x < y) { if (fail()) consume(x) } // #guardConditionDead
            if (x < y) return if (x == 7) "TAG" else "dead" // @guardConditionDead
            return "ge"
        }
        fun shortConditionDead(x: Int, y: Int): String {
            if (x < y && fail()) consume(x) // #shortConditionDead
            if (x < y) return if (x == 7) "TAG" else "dead" // @shortConditionDead
            return "ge"
        }
        fun shortConditionLive(x: Int, y: Int): String {
            if (x > y && fail()) consume(x)
            if (x < y) return if (x == 7) "TAG" else "dead" // @shortConditionLive
            return "ge"
        }
    """.trimIndent()

    private val lines = source.lines()
    private val unguarded = listOf(
        "doBreakDead", "escapingBreak", "caughtBreakDead", "competingDead", "constantFinallyDead", "finallyArgDead", "loopExitDead",
    )
    private val dead = listOf(
        "nothingDead", "finallyDead", "loopDead", "doWhileDead", "eagerArgument", "eagerReceiver",
        "setLocal", "setField", "stringArg", "varargs", "spreadArg", "boundReference", "guardConditionDead", "shortConditionDead",
    ) + unguarded
    private val guarded = dead - unguarded.toSet()
    private val live = listOf(
        "nothingLive", "finallyLive", "rangeAfterFinally", "loopLive", "doWhileLive", "catchLive", "finallyThrowsLive",
        "breakLive", "continueLive", "mutableLive", "freshLive", "doContinueLive",
        "normalCleanup", "competingLive", "caughtBreakLive", "mutableFinallyLive", "deferredLive",
        "finallyArgLive", "loopExitLive", "lazyLive", "declLive", "conditionalArgLive", "shortConditionLive",
    )
    private val inputs = listOf(1 to 2, 7 to 9, 9 to 2, 7 to 7, 3 to 30, 7 to 2)

    private fun lineOf(tag: String) = lines.indexOfFirst { it.trimEnd().endsWith("// $tag") }.also { assertTrue(it >= 0, tag) } + 1

    private fun observe(loader: ClassLoader, name: String, input: Pair<Int, Int>): Any =
        try { loader.call(name, input.first, input.second)!! } catch (ex: InvocationTargetException) { ex.targetException.javaClass.name }

    @Test
    fun `a body that cannot follow its completed guard loses its mutants and reachable twins keep them`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        compile(source, catalog)
        val equalities = MutantCatalog.read(catalog).filter { it.operator == "NegateEquality" }.map { it.line }

        for (name in dead) assertEquals(0, equalities.count { it == lineOf("@$name") }, "$name should be dead")
        for (name in live) assertEquals(1, equalities.count { it == lineOf("@$name") }, "$name should stay live")
    }

    @Test
    fun `no active mutant or an unrelated one behaves like the ordinary build`(@TempDir dir: File) {
        val regular = compile(source, enabled = false)
        val instrumented = compile(source, File(dir, "mutants.tsv"))

        for (id in listOf(NO_MUTANT, ":other#1")) {
            activeMutant = id
            for (name in dead + live) for (input in inputs) {
                assertEquals(observe(regular, name, input), observe(instrumented, name, input), "$name $input $id")
            }
        }
    }

    @Test
    fun `the surviving equality mutants change what the reachable bodies return`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val mutants = MutantCatalog.read(catalog)

        for (name in live) {
            val site = mutants.single { it.operator == "NegateEquality" && it.line == lineOf("@$name") }
            activeMutant = NO_MUTANT
            val original = inputs.map { observe(loader, name, it) }
            activeMutant = site.id
            assertNotEquals(original, inputs.map { observe(loader, name, it) }, name)
        }
    }

    @Test
    fun `a mutated finally guard lets the break out to the original body that was left out`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val line = lineOf("#escapingBreak")
        // 한 줄의 비교 둘 중 뒤의 것이 finally의 `x < y`임.
        val finallyGuard = MutantCatalog.read(catalog).filter { it.operator == "NegateComparison" && it.line == line }.maxByOrNull { it.column }!!
        assertEquals("b", observe(loader, "escapingBreak", 7 to 9))
        activeMutant = finallyGuard.id
        assertEquals("TAG", observe(loader, "escapingBreak", 7 to 9))
        assertEquals("dead", observe(loader, "escapingBreak", 1 to 2))
    }

    @Test
    fun `an active guard mutant still runs the original body behind it`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val mutants = MutantCatalog.read(catalog)

        for (name in guarded) {
            val guard = mutants.single { it.operator == "NegateComparison" && it.line == lineOf("#$name") }
            activeMutant = guard.id
            // `x < y`가 `x >= y`가 되어 guard를 지나면 뒤 본문의 원래 조건이 그대로 돎.
            assertEquals("dead", observe(loader, name, 1 to 2), name)
            assertEquals("TAG", observe(loader, name, 7 to 9), name)
        }
    }
}
