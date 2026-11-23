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

    private val source = """
        @Suppress("mutakt") fun fail(): Nothing = throw IllegalStateException("fail")
        @Suppress("mutakt") fun touch() {}
        @Suppress("mutakt") fun other(x: Int) = 10 - x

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
    """.trimIndent()

    private val lines = source.lines()
    private val dead = listOf("nothingDead", "finallyDead", "loopDead", "doWhileDead", "doBreakDead")
    private val guarded = dead - "doBreakDead"
    private val live = listOf(
        "nothingLive", "finallyLive", "loopLive", "doWhileLive", "catchLive", "finallyThrowsLive",
        "breakLive", "continueLive", "mutableLive", "freshLive", "doContinueLive",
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
