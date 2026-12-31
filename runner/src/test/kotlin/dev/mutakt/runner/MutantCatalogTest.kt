package dev.mutakt.runner

import dev.mutakt.runtime.MutantSwitch
import dev.mutakt.testing.IsolatedMutantRuntime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class MutantCatalogTest {
    private val header = "id\toperator\tfile\tline\tcolumn"

    private fun read(dir: File, vararg lines: String) =
        MutantCatalog.read(File(dir, "mutants.tsv").apply { writeText(lines.joinToString("\n")) })

    private fun invalid(dir: File, vararg lines: String): String =
        assertThrows(InvalidCatalogException::class.java) { read(dir, *lines) }.message!!

    @Test
    fun `a catalog in the compiler's format is read in order, including the default module and a hash in the module`(@TempDir dir: File) {
        val mutants = read(dir, header, "#0\tNegateComparison\tA.kt\t1\t2", ":app#12\tZeroReturn\tD:/src/B.kt\t30\t4", "a#b#3\tNullReturn\tC.kt\t5\t1", "")
        assertEquals(listOf("#0", ":app#12", "a#b#3"), mutants.map { it.id })
        assertEquals(Mutant("#0", "NegateComparison", "A.kt", 1, 2), mutants.first())
        // 머리글만 있는 목록은 변이체가 없는 목록임.
        assertEquals(emptyList<Mutant>(), read(dir, header))
        // 줄·열은 양의 Int이기만 하면 읽음. 번호와 달리 `+1`·`01`도 받음.
        assertEquals(listOf(1 to 2, 3 to 4), read(dir, header, ":#0\tZeroReturn\tA.kt\t+1\t02", ":#1\tZeroReturn\tA.kt\t03\t+4").map { it.line to it.column })
    }

    @Test
    fun `a missing header or a malformed line is rejected instead of dropping or misreading a mutant`(@TempDir dir: File) {
        // 머리글이 없으면 첫 변이체가 머리글로 읽혀 조용히 사라지던 경우.
        assertTrue("first line" in invalid(dir, ":#0\tNegateComparison\tA.kt\t1\t1", ":#1\tNegateComparison\tA.kt\t2\t1"))
        assertTrue("first line" in invalid(dir))
        assertTrue("5 tab-separated" in invalid(dir, header, ":#0\tNegateComparison\tA.kt\t1"))
        assertTrue("5 tab-separated" in invalid(dir, header, ":#0\tNegateComparison\tA.kt\t1\t1\textra"))
        assertTrue("line 3" in invalid(dir, header, ":#0\tNegateComparison\tA.kt\t1\t1", ":#1\t\tA.kt\t1\t1"))
        assertTrue("operator" in invalid(dir, header, ":#0\t \tA.kt\t1\t1"))
        assertTrue("file" in invalid(dir, header, ":#0\tNegateComparison\t\t1\t1"))
    }

    @Test
    fun `ids must be canonical and unique and positions positive`(@TempDir dir: File) {
        for (id in listOf("", "0", ":app", ":app#", ":app#-1", ":app#+3", ":app#03", ":app#2147483648", ":app# 3", ":app#3x", ":app#${'٣'}")) {
            assertTrue("mutant id" in invalid(dir, header, "$id\tNegateComparison\tA.kt\t1\t1"), id)
        }
        assertTrue("more than once" in invalid(dir, header, ":#1\tNegateComparison\tA.kt\t1\t1", ":#1\tZeroReturn\tA.kt\t2\t1"))
        for (position in listOf("0", "-1", "x", "", "2147483648")) {
            assertTrue("line number" in invalid(dir, header, ":#0\tNegateComparison\tA.kt\t$position\t1"), position)
            assertTrue("column number" in invalid(dir, header, ":#0\tNegateComparison\tA.kt\t1\t$position"), position)
        }
    }

    @Test
    fun `the runner and the runtime agree on which ids are canonical`() {
        val ids = listOf("#0", ":app#3", "a#b#3", ":app#2147483647", ":app#2147483648", ":app#-1", ":app#+3", ":app#03", ":app#00",
            ":app#", ":app", "#", ":app#3 ", ":app#${'٣'}")
        val outer = MutantSwitch.getActiveMutant()
        IsolatedMutantRuntime(javaClass.classLoader).use { fixture ->
            for (id in ids) {
                fixture.active = id
                // 런타임이 켜는 번호는 되돌려 읽어도 같은 번호임.
                assertEquals(isCanonicalMutantId(id), fixture.active == id, id)
                assertEquals(outer, MutantSwitch.getActiveMutant())
            }
        }
    }
}
