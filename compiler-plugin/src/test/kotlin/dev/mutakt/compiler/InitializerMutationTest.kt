package dev.mutakt.compiler

import dev.mutakt.runtime.NO_MUTANT
import dev.mutakt.runtime.activeMutant
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class InitializerMutationTest {
    @AfterEach
    fun reset() {
        activeMutant = NO_MUTANT
    }

    @Test
    fun `property initializers and init blocks are mutated`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(
            """
            val top = System.getProperty("none") == null
            class Member {
                val field = System.getProperty("none") == null
                val fromInit: Boolean
                init { fromInit = System.getProperty("none") == null }
                companion object { val inCompanion = System.getProperty("none") == null }
            }
            object Single { val inObject = System.getProperty("none") == null }
            val lazily by lazy { System.getProperty("none") == null }
            fun readTop() = top
            fun readField() = Member().field
            fun readInit() = Member().fromInit
            fun readCompanion() = Member.inCompanion
            fun readObject() = Single.inObject
            fun readLazy() = lazily
            """,
            catalog,
        )
        val idOnLine = MutantCatalog.read(catalog).associate { it.line to it.id }
        assertEquals(setOf(2, 4, 6, 7, 9, 10), idOnLine.keys)

        // static 값은 클래스를 처음 쓸 때 한 번 계산되므로, 변이체를 켠 뒤 처음 읽음. companion 값은 바깥 클래스 `Member`를
        // 처음 쓸 때 계산되어서 `Member()`를 만드는 것보다 먼저 읽음.
        listOf(2 to "readTop", 7 to "readCompanion", 4 to "readField", 6 to "readInit", 9 to "readObject", 10 to "readLazy")
            .forEach { (line, reader) ->
                activeMutant = idOnLine.getValue(line)
                assertEquals(false, loader.call(reader), reader)
            }
    }

    @Test
    fun `constants and enum entry arguments are left alone`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(
            """
            const val CONSTANT = 1 > 0
            enum class Flag(val on: Boolean) { A(System.getProperty("none") == null) }
            fun readConstant() = CONSTANT
            """,
            catalog,
        )

        assertEquals(emptyList<Mutant>(), MutantCatalog.read(catalog))
        assertEquals(true, loader.call("readConstant"))
    }
}
