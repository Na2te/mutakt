package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * 변이 지점이 너무 많아 통째로 건너뛴 함수나 초기값 안에서도, 따로 JVM 메서드·클래스가 되는 람다·지역 클래스·익명 객체는 자기
 * 상한으로 변이하는지 봄. 인라인 함수에 넘긴 람다는 바깥 메서드와 함께 건너뜀.
 */
class SkippedMethodNestedCodeTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    // `rep`가 람다를 600번 읽어서 안의 비교 하나가 상한 500을 혼자 넘음.
    private val source = """
        inline fun rep(f: () -> Unit) { ${"f(); ".repeat(600)} }
        class Writer(val write: (Int) -> Unit) { fun record(value: Int) { write(value) } }
        fun big(x: Int): String {
            var s = 0
            rep { if (x < 3) s++ } // inline
            val lam = { y: Int -> y < 3 } // lambda
            class Local { fun m(z: Int) = z == 4 } // local
            val obj = object { fun k(w: Int) = w > 5 } // object
            val inl = listOf(1).map { it < 9 } // inlineMap
            listOf(x).forEach(Writer { if (it < 0) s++ }::record) // reference
            return "" + s + lam(x) + Local().m(x) + obj.k(x) + inl
        }
        class Holder(val x: Int) {
            val field: String = run {
                var s = 0
                rep { if (x < 3) s++ } // initializerInline
                val l = { y: Int -> y > 7 } // initializerLambda
                "" + s + l(1)
            }
        }
    """.trimIndent()

    private val lines = source.lines()
    private fun lineOf(tag: String) = lines.indexOfFirst { it.trimEnd().endsWith("// $tag") } + 1

    @Test
    fun aBoundReceiverKeepsItsLambdaWhenForwardedInlineCopiesExceedTheLimit(@TempDir dir: File) {
        val sample = """
            @Suppress("mutakt") inline fun copies(test: () -> Boolean): Boolean {
                ${"test(); ".repeat(500)}return test()
            }
            @Suppress("mutakt") inline fun forward(test: () -> Boolean) = copies(test)
            class Box(val f: (Int) -> Int) {
                @Suppress("mutakt") fun apply(n: Int) = f(n)
            }
            fun bound(x: Int): (Int) -> Int {
                forward { x > 0 }
                return Box { n -> n + 3 }::apply
            }
            @Suppress("mutakt") fun read(x: Int) = bound(x)(x)
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val output = StringBuilder()
        val loader = compile(sample, catalog, output = output)
        assertTrue("function bound not mutated: 501 mutation points" in output, "$output")
        val site = MutantCatalog.read(catalog).single()
        assertEquals("ReplaceArithmetic", site.operator)
        assertTrue("n + 3" in sample.lines()[site.line - 1])
        assertEquals(8, loader.call("read", 5))
        activeMutant = site.id
        assertEquals(2, loader.call("read", 5))
    }

    @Test
    fun `lambdas and classes inside a skipped method get their own budget while inline bodies stay skipped`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val output = StringBuilder()
        val loader = compile(source, catalog, output = output)
        val mutants = MutantCatalog.read(catalog)
        fun sites(tag: String) = mutants.filter { it.line == lineOf(tag) }

        assertTrue("function big not mutated" in output, "$output")
        assertTrue("initializers of Holder not mutated" in output, "$output")
        for (tag in listOf("inline", "inlineMap", "initializerInline")) assertEquals(emptyList<Mutant>(), sites(tag), tag)
        for (tag in listOf("lambda", "local", "object", "initializerLambda")) assertTrue(sites(tag).isNotEmpty(), tag)
        assertTrue(sites("reference").none { it.operator == "RemoveUnitCall" })

        // 건너뛰지 않은 람다의 변이체는 실제로 동작을 바꿈. 켜지 않으면 원래와 같음.
        assertEquals("0falsefalsefalse[true]", loader.call("big", 5))
        activeMutant = sites("lambda").first { it.operator == "NegateComparison" }.id
        assertEquals("0truefalsefalse[true]", loader.call("big", 5))
        activeMutant = sites("reference").single { it.operator == "NegateComparison" }.id
        assertEquals("1falsefalsefalse[true]", loader.call("big", 5))
    }
}
