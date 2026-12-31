package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class CompilerFixtureIsolationTest {
    @Test
    fun `selecting a fixture mutation leaves the compiler's startup selection active`(@TempDir dir: File) {
        val outer = MutantSwitch.getActiveMutant()
        val catalog = File(dir, "mutants.tsv")
        val fixture = compile("fun answer(n: Int) = n", catalog, module = ":fixture")
        val mutant = MutantCatalog.read(catalog).single()
        try {
            activeMutant = MutantSwitch.NO_MUTANT
            assertEquals(7, fixture.call("answer", 7))
            activeMutant = mutant.id
            assertEquals(0, fixture.call("answer", 7))
            assertEquals(outer, MutantSwitch.getActiveMutant())
        } finally {
            activeMutant = MutantSwitch.NO_MUTANT
        }
    }
}
