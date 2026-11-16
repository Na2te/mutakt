package dev.mutakt.compiler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** Gradle 플러그인이 빌드 디렉터리를 넘기듯, `exclude`로 준 디렉터리 아래의 소스만 변이하지 않는지 봄. */
class ExcludedSourcesTest {
    @Test
    fun `sources under an excluded directory get no mutants`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        // 옵션은 여러 번 줄 수 있음. 상관없는 `dir`을 뒤에 더 줘도 먼저 준 디렉터리가 그대로 적용됨.
        compile("fun isAdult(age: Int) = age >= 18", catalog, exclude = listOf(compileRoot.toFile(), dir))
        assertEquals(emptyList<Mutant>(), MutantCatalog.read(catalog))
    }

    @Test
    fun `a directory that only shares the start of the name is not excluded`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        // 소스 경로는 문자열로는 `.../comp`로 시작하지만 `comp`와 `compile`은 다른 디렉터리임.
        // `build`를 빼도 `build-logic`의 소스는 변이해야 하는 것과 같음.
        val comp = compileRoot.resolveSibling("comp").toFile()
        compile("fun isAdult(age: Int) = age >= 18", catalog, exclude = listOf(comp))
        // 비교 둘과 Boolean 반환값 둘.
        assertEquals(
            listOf("NegateComparison", "ConditionalBoundary", "TrueReturn", "FalseReturn"),
            MutantCatalog.read(catalog).map { it.operator },
        )
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `on Windows the letter case of the excluded directory does not matter`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val upperCase = File(compileRoot.toString().uppercase())
        compile("fun isAdult(age: Int) = age >= 18", catalog, exclude = listOf(upperCase))
        assertEquals(emptyList<Mutant>(), MutantCatalog.read(catalog))
    }
}
