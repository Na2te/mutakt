package dev.mutakt.compiler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * 목록의 파일 칸은 이스케이프하지 않으므로, 칸이나 줄을 가르는 탭·줄바꿈이 든 경로는 깨진 목록을 쓰는 대신 거절하는지 봄.
 * 평범한 Windows·POSIX 경로는 이전과 똑같이 적히고 읽혀야 함.
 */
class MutantCatalogPathTest {
    private fun mutant(file: String, index: Int = 0) = Mutant("#$index", "NegateComparison", file, 3, 5)

    @Test
    fun `ordinary Windows and POSIX paths are written and read back unchanged`(@TempDir dir: File) {
        val paths = listOf("C:\\work\\my app\\src\\A.kt", "D:/work/src/한글 파일.kt", "/home/user/src/A.kt", "src\\B.kt", "a\\tb.kt", "a b/c#d.kt")
        val target = File(dir, "mutants.tsv")
        MutantCatalog.write(target, paths.mapIndexed { i, path -> mutant(path, i) })

        assertEquals(paths, MutantCatalog.read(target).map { it.file })
        assertTrue(target.readText().startsWith("id\toperator\tfile\tline\tcolumn\n"))
    }

    @Test
    fun `a path with a tab, carriage return or line feed is rejected once and nothing is written`(@TempDir dir: File) {
        val unsafe = listOf("a\tb.kt", "a\nb.kt", "a\rb.kt")
        val target = File(dir, "mutants.tsv")
        val mutants = listOf(mutant("ok.kt", 0)) + unsafe.mapIndexed { i, path -> mutant(path, i + 1) } + mutant(unsafe[0], 4)

        assertEquals(unsafe, MutantCatalog.unrepresentablePaths(mutants))
        assertEquals("a\\tb.kt, a\\nb.kt, a\\rb.kt", MutantCatalog.describe(unsafe))
        val failure = assertThrows(IllegalArgumentException::class.java) { MutantCatalog.write(target, mutants) }
        assertTrue("a\\tb.kt" in failure.message.orEmpty(), failure.message)
        assertEquals(false, target.exists())
        assertEquals(emptyList<String>(), MutantCatalog.unrepresentablePaths(listOf(mutant("C:\\a b\\c.kt"))))
    }
}
