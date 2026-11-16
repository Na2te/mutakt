package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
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
        val mutants = MutantCatalog.read(catalog)
        val idOnLine = mutants.filter { it.operator == "NegateEquality" }.associate { it.line to it.id }
        assertEquals(setOf(2, 4, 6, 7, 9, 10), idOnLine.keys)
        // 초기값 비교 하나씩과, Boolean을 돌려주는 `read…` 함수마다 반환값 변이체 둘.
        assertEquals(
            List(6) { "NegateEquality" } + List(6) { listOf("TrueReturn", "FalseReturn") }.flatten(),
            mutants.map { it.operator },
        )
        assertEquals((11..16).flatMap { listOf(it, it) }, mutants.drop(6).map { it.line })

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

        // `const val`과 enum 항목의 인자는 그대로임. `readConstant`는 상수 `true`가 펼쳐진 반환이라 FalseReturn만 받음.
        assertEquals(listOf("FalseReturn" to 4), MutantCatalog.read(catalog).map { it.operator to it.line })
        assertEquals(true, loader.call("readConstant"))
        activeMutant = MutantCatalog.read(catalog).single().id
        assertEquals(false, loader.call("readConstant"))
    }
}
