package dev.mutakt.compiler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** `@Suppress("mutakt")`를 붙인 함수·클래스·파일만 변이하지 않는지 봄. */
class SuppressTest {
    @Test
    fun `functions and classes marked @Suppress("mutakt") get no mutants`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        compile(
            """
            fun isAdult(age: Int) = age >= 18
            @Suppress("mutakt") fun table(x: Int) = x < 1
            @Suppress("UNUSED_PARAMETER", "mutakt") fun unused(x: Int, y: Int) = x < 1
            @Suppress("mutakt") class Rules(val x: Int) {
                val positive = x > 0
                fun any(xs: List<Int>) = xs.any { it < x }
                class Nested { fun f(x: Int) = x < 1 }
            }
            @Suppress("unused") fun kept(x: Int) = x == 1
            """.trimIndent(),
            catalog,
            // 모르는 이름의 `@Suppress`를 컴파일러가 경고하면 -Werror(allWarningsAsErrors)를 켠 빌드가 실패함.
            arguments = listOf("-Werror"),
        )

        // 안쪽의 프로퍼티 초기값·람다·중첩 클래스도 빠짐. 다른 이름만 적은 `@Suppress`는 변이를 막지 않음.
        // `isAdult`·`kept`는 비교와 Boolean 반환값 변이체를 모두 받음. 막힌 함수·클래스는 반환값도 바꾸지 않음.
        assertEquals(
            listOf(1 to "NegateComparison", 1 to "ConditionalBoundary", 1 to "TrueReturn", 1 to "FalseReturn",
                9 to "NegateEquality", 9 to "TrueReturn", 9 to "FalseReturn"),
            MutantCatalog.read(catalog).map { it.line to it.operator },
        )
    }

    @Test
    fun `a file marked @file Suppress("mutakt") gets no mutants`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        compile("@file:Suppress(\"mutakt\")\nval adult = 18 > 0\nfun isAdult(age: Int) = age >= 18", catalog)
        assertEquals(emptyList<Mutant>(), MutantCatalog.read(catalog))
    }
}
