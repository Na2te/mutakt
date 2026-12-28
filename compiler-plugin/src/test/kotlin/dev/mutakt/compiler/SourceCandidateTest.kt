package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class SourceCandidateTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    @Test
    fun `nullable floating point equality keeps both nulls and a folded sum remains editable`(@TempDir dir: File) {
        val source = """
            fun same(a: Double?, b: Double?) = a == b
            fun sum() = 2 + 3
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val sites = MutantCatalog.read(catalog)
        fun values() = listOf(
            loader.call("same", null, null), loader.call("same", 1.5, null),
            loader.call("same", 1.5, 1.5), loader.call("sum"),
        )
        assertEquals(listOf(true, false, true, 5), values())
        activeMutant = sites.single { it.operator == "NegateEquality" }.id
        assertEquals(listOf(false, true, false, 5), values())
        activeMutant = sites.single { it.operator == "ReplaceArithmetic" }.id
        assertEquals(listOf(true, false, true, -1), values())
    }

    @Test
    fun `the first declaration can be suppressed and return locations point to the called function`(@TempDir dir: File) {
        val source = """
            @Suppress("mutakt") class Ignored { fun hidden(x: Int) = x + 1 }
            @Suppress("mutakt") fun step(x: Int) = x
            class Helper { @Suppress("mutakt") fun sum(a: Int, b: Int) = a + b }
            fun invoke(x: Int) = step(x)
            fun swapped() = Helper().sum(b = step(1), a = step(2))
            fun length(x: Any?): Int { if (!(x is String)) return 0; return x.length }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val sites = MutantCatalog.read(catalog)
        val lines = source.lines()
        val scope = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }
        val ignored = scope.single { it[0] == "skipped_range" && it[3] == "class Ignored" }
        assertEquals("1", ignored[2])
        assertEquals("reason=suppressed;column=1;end_line=1;end_column=${lines.first().length}", ignored[4])
        assertEquals(emptyList<Int>(), sites.filter { it.line == 1 || it.operator == "RemoveBooleanNegation" }.map { it.line })
        val skip = scope.single { it[0] == "smart_cast_skipped" && it[3] == "RemoveBooleanNegation" }
        assertEquals("6", skip[2])
        val returns = sites.filter { it.operator == "ZeroReturn" }.associateBy { it.line }
        assertEquals(lines[3].indexOf("step") + 1, returns.getValue(4).column)
        assertEquals(lines[4].indexOf("sum") + 1, returns.getValue(5).column)
        assertEquals(0, loader.call("length", null))
        assertEquals(3, loader.call("length", "abc"))
        assertEquals(9, loader.call("invoke", 9))
        assertEquals(3, loader.call("swapped"))
        activeMutant = returns.getValue(4).id
        assertEquals(0, loader.call("invoke", 9))
        activeMutant = returns.getValue(5).id
        assertEquals(0, loader.call("swapped"))
    }
}
