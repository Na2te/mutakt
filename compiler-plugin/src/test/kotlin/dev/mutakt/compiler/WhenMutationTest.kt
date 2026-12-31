package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** 소스의 분기 키와 guard 조건마다 해당 위치에 변이가 생기는지 확인함. */
class WhenMutationTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    @Test
    fun anUnfoldableConstantKeepsItsSwitchKeysAndException(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val source = """
            fun pick(x: Int) = when (x) { 1 / 0 -> "first"; 2 -> "second"; else -> "last" }
            fun observe(x: Int) = try { pick(x) } catch (e: ArithmeticException) { "division" }
            fun dynamic(x: Int, key: Int) = when (x) { key -> "first"; 2 -> "second"; else -> "last" }
        """.trimIndent()
        val loader = compile(source, catalog)
        val mutants = MutantCatalog.read(catalog)
        assertEquals("division", loader.call("observe", 2))
        assertEquals(emptyList<Mutant>(), mutants.filter { it.line == 1 })
        val keys = mutants.filter { it.line == 3 }
        assertEquals(listOf("NegateEquality", "NegateEquality"), keys.map { it.operator })
        assertEquals("second", loader.call("dynamic", 2, 7))
        activeMutant = keys.first().id
        assertEquals("first", loader.call("dynamic", 2, 7))
    }

    @Test
    fun `source keys and guard conditions have individual mutants across JVM dispatch forms`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        compile(
            """
            enum class E { A, B }
            const val BASE = 10
            fun values(x: Int) = when (x) { 1 -> "a"; 2, 3 -> "b"; else -> "c" }
            fun folded(x: Int) = when (x) { BASE + 1 -> "a"; BASE + 2 -> "b"; else -> "c" }
            fun chars(c: Char) = when (c) { 'a' -> 1; 'b' -> 2; else -> 3 }
            fun unsigned(u: UInt) = when (u) { 1u -> "a"; 2u -> "b"; else -> "c" }
            fun strings(s: String?) = when (s) { "a" -> 1; "b" -> 2; "c" -> 3; null -> 4; else -> 5 }
            fun entries(e: E?) = when (e) { E.A -> 1; null -> 2; else -> 3 }
            fun longs(x: Long) = when (x) { 1L -> "a"; 2L -> "b"; else -> "c" }
            fun doubles(d: Double) = when (d) { 1.0 -> "a"; else -> "b" }
            fun variable(x: Int, limit: Int) = when (x) { 1 -> "a"; 2 -> "b"; limit -> "c"; else -> "d" }
            fun named(x: Int) = when (val y = x) { 1 -> "a"; 2 -> "b"; else -> if (y == 5) "c" else "d" }
            fun guarded(x: Int, flag: Int) = when (x) { 1 if flag == 2 -> "a"; else if flag == 3 -> "b"; else -> "c" }
            fun booleans(x: Boolean, a: Int, b: Int) = when (x) { (a == b) -> 1; else -> 2 }
            fun noSubject(x: Int) = when { x == 1 -> "a"; else -> "b" }
            fun empty(x: Int) { when (x) {}; when {} }
            fun mixedEntries(e: E, f: E) = when (e) { E.A -> 1; E.B if f == E.A -> 2; f -> 3; else -> 4 }
            fun calledEntry(e: E) = when (e) { E.A -> 1; pick() -> 2; else -> 3 }
            fun pick() = E.B
            fun one(x: Int) = when (x) { 1 -> "a"; else -> "b" }
            fun twoHashes(s: String) = when (s) { "Aa" -> 1; "BB" -> 2; "c" -> 3; else -> 4 }
            """.trimIndent(),
            catalog,
        )

        val mutants = MutantCatalog.read(catalog)
        // `when`의 결과를 Int로 돌려주는 함수는 반환값 변이체 하나를 받음. `when` 식은 그대로 임시 변수에 들어가 백엔드가
        // switch로 바꾸는 판단은 같음.
        assertEquals(listOf(5, 7, 8, 14, 17, 18, 21), mutants.filter { it.operator == "ZeroReturn" }.map { it.line })
        assertEquals(listOf("ZeroReturn"), mutants.map { it.operator }.filter { it.endsWith("Return") }.distinct())
        val mutantsPerLine = mutants.filterNot { it.operator == "ZeroReturn" }.groupingBy { it.line }.eachCount()
        // 3행은 쉼표로 묶은 키 `1`·`2`·`3`, 4행은 계산된 키 둘, 5행은 Char 키 둘, 6행은 UInt 키 둘, 7행은 String 키 셋과 `null`,
        // 8행은 nullable enum의 `E.A`와 `null` 키로 키마다 하나씩 변이함. 10행은 non-null Double의 키 하나도 변이함.
        // 12행은 두 리터럴 case와 본문 비교를 변이함. 17행은 원래 키 `E.A`·`E.B`·`f`와 guard 안의 `f == E.A`로 넷임. 18행은
        // 호출과 비교하는 분기가 있어 백엔드가 바꾸지 않음. 20·21행은 값이 하나뿐이거나 String 해시가 둘뿐(`"Aa"`·`"BB"`는
        // 해시가 같음)이라 백엔드가 if 사슬로 만듦.
        assertEquals(
            mapOf(
                3 to 3, 4 to 2, 5 to 2, 6 to 2, 7 to 4, 8 to 2, 9 to 2, 10 to 1, 11 to 3, 12 to 3, 13 to 3, 14 to 2, 15 to 1,
                17 to 4, 18 to 2, 20 to 1, 21 to 3,
            ),
            mutantsPerLine,
        )
    }

    @Test
    fun `constant case arithmetic preserves switch lowering and mutations outside cases`(@TempDir dir: File) {
        val source = """
            const val BASE = 10
            fun choose(x: Int, y: Int) = when (x + 1) {
                BASE + 1 -> y + 2
                BASE + 2 -> y + 3
                else -> y + 4
            }
            fun nullSubject(): Any = try {
                when (dev.mutakt.compiler.JavaStrings.lyingNotNull()) {
                    "a" + (BASE + 1) -> 1
                    "b" + (BASE + 2) -> 2
                    else -> 3
                }
            } catch (e: NullPointerException) { "NPE" }
        """
        val regular = compile(source, enabled = false)
        val catalog = File(dir, "constant-cases.tsv")
        val instrumented = compile(source, catalog)
        assertEquals("NPE", regular.call("nullSubject"))
        assertEquals(regular.call("nullSubject"), instrumented.call("nullSubject"))
        for (x in listOf(10, 11, 20)) {
            assertEquals(regular.call("choose", x, 5), instrumented.call("choose", x, 5))
        }
        val all = MutantCatalog.read(catalog)
        // 산술 넷, 계산된 키 둘의 `==`(4·5행), `nullSubject`의 String 키 둘의 `==`, `choose`가 돌려주는 Int의 반환값 변이체.
        // `nullSubject`는 Any를 돌려줌. 키 안의 `BASE + 1`은 접힌 상수라 산술 변이체가 없음.
        val stringLines = listOf("\"a\" + ", "\"b\" + ").map { key -> source.lines().indexOfFirst { it.trim().startsWith(key) } + 1 }
        assertEquals(mapOf("ReplaceArithmetic" to 4, "NegateEquality" to 4, "ZeroReturn" to 1), all.groupingBy { it.operator }.eachCount())
        val (mutants, returns) = all.filter { it.operator != "NegateEquality" }.partition { it.operator == "ReplaceArithmetic" }
        assertEquals(listOf(3, 4, 5, 6), mutants.map { it.line }.sorted())
        assertEquals(listOf(3), returns.map { it.line })
        val equalities = all.filter { it.operator == "NegateEquality" }
        val keys = equalities.filter { it.line in 4..5 }
        assertEquals(listOf(4, 5), keys.map { it.line })
        assertEquals(stringLines, equalities.filterNot { it.line in 4..5 }.map { it.line })
        // 대상은 `x + 1`. 첫 키(11)를 뒤집으면 11도 `else`로 가고 다른 값이 첫 분기로 감. 둘째 키(12)를 뒤집으면 12가 `else`로 감.
        val flips = listOf(Triple(keys[0], 10, 9), Triple(keys[0], 20, 7), Triple(keys[1], 11, 9), Triple(keys[1], 20, 8))
        for ((key, x, expected) in flips) {
            activeMutant = key.id
            assertEquals(expected, instrumented.call("choose", x, 5), "$key x=$x")
        }
        // 널이 든 non-null String은 switch가 `hashCode()`에서 바로 NPE를 내므로, 키를 켜도 일반 빌드처럼 NPE임.
        for (key in equalities.filterNot { it.line in 4..5 }) {
            activeMutant = key.id
            assertEquals("NPE", instrumented.call("nullSubject"), "$key")
        }
        activeMutant = returns.single().id
        assertEquals(0, instrumented.call("choose", 10, 5))
        assertEquals("NPE", instrumented.call("nullSubject"))
        for (mutant in mutants) {
            activeMutant = mutant.id
            val x = when (mutant.line) { 5 -> 11; 6 -> 20; else -> 10 }
            val expected = when (mutant.line) { 3 -> 9; 4 -> 3; 5 -> 2; else -> 1 }
            assertEquals(expected, instrumented.call("choose", x, 5), mutant.toString())
            assertEquals("NPE", instrumented.call("nullSubject"))
        }
    }

    @Test
    fun `a Java @NotNull String subject throws on null like the regular build, also with one branch`() {
        val loader = compile(
            """
            fun pick(): Any = try {
                when (dev.mutakt.compiler.JavaStrings.lyingNotNull()) { "a" -> 1; else -> 2 }
            } catch (e: NullPointerException) {
                "NPE"
            }
            """,
        )

        // 분기가 적은 String `when`은 if 사슬이 되지만, Java가 `@NotNull`이라 한 대상은 하나여도 switch가 되어
        // `hashCode()`에서 NPE가 남. 고치기 전에도 통과하는 검사로, 이 비교를 변이해 switch가 사라지지 않게 지킴.
        assertEquals("NPE", loader.call("pick"))
    }

    @Test
    fun `a null enum subject behaves like the regular build`() {
        val source =
            """
            enum class E { A, B, C }
            @Suppress("UNCHECKED_CAST") fun <T> nul(): T = null as T
            fun other() = E.B
            inline fun npe(block: () -> Any): Any = try { block() } catch (e: NullPointerException) { "NPE" }
            fun entries() = npe { when (nul<E>()) { E.A -> 1; E.B -> 2; else -> 3 } }
            fun mixed() = npe { val f = other(); when (nul<E>()) { E.A -> 1; f -> 2; else -> 3 } }
            fun called() = npe { when (nul<E>()) { E.A -> 1; other() -> 2; else -> 3 } }
            fun less(n: Int) = npe { when (nul<E>()) { E.A -> 1; else if n < 5 -> 2; else -> 3 } }
            fun range(n: Int) = npe { when (nul<E>()) { E.A -> 1; else if n in 1..5 -> 2; else -> 3 } }
            const val BASE = 10
            fun constant() = npe { when (nul<E>()) { E.A -> 1; else if BASE > 5 -> 2; else -> 3 } }
            const val OFF = false
            fun negated() = npe { when (nul<E>()) { E.A -> 1; else if !OFF -> 2; else -> 3 } }
            fun nested() = npe { when (nul<E>()) { E.A -> 1; else if !(if (true) OFF else true) -> 2; else -> 3 } }
            fun named() = npe { when (nul<E>()) { E.A -> 1; else if E.B.name == "B" -> 2; else -> 3 } }
            class Holder {
                private val hidden = E.B
                @JvmField val field = E.B
                val open = E.B
                private val ready = false
                companion object { val SHARED = E.B }
                fun hidden() = npe { when (nul<E>()) { E.A -> 1; hidden -> 2; else -> 3 } }
                fun field() = npe { when (nul<E>()) { E.A -> 1; field -> 2; else -> 3 } }
                fun shared() = npe { when (nul<E>()) { E.A -> 1; SHARED -> 2; else -> 3 } }
                fun ready() = npe { when (nul<E>()) { E.A -> 1; else if ready -> 2; else -> 3 } }
                fun open() = npe { when (nul<E>()) { E.A -> 1; open -> 2; else -> 3 } }
            }
            """
        val regular = compile(source, enabled = false)
        val loader = compile(source)

        // 평소 빌드는 enum `when`의 항목 비교를 분기 앞에서 읽은 `ordinal()`과의 비교로 바꿔 널에서 NPE가 남. 항목 비교를
        // 변이하면 이 읽기가 빠져 `else`로 감. `other()`·`n < 5`·public 프로퍼티처럼 분기 조건에 호출이 남으면 평소 빌드도
        // 바꾸지 않음. private·`@JvmField`·companion 프로퍼티와 `in 1..5`는 그 전에 백엔드가 필드 읽기나 비교로 바꿈.
        // 상수 조건을 변이해도 일반 빌드의 ordinal 읽기와 NPE를 보존해야 함.
        assertEquals("NPE", loader.call("entries"))
        assertEquals("NPE", loader.call("mixed"))
        assertEquals(3, loader.call("called"))
        assertEquals(3, loader.call("less", 7))
        assertEquals("NPE", loader.call("range", 7))
        assertEquals("NPE", regular.call("constant"))
        assertEquals(regular.call("constant"), loader.call("constant"))
        for (name in listOf("negated", "nested", "named")) {
            assertEquals(regular.call(name), loader.call(name), name)
        }
        val holder = loader.loadClass("Holder").getConstructor().newInstance()
        for (name in listOf("hidden", "field", "shared", "ready")) {
            assertEquals("NPE", holder.javaClass.getMethod(name).invoke(holder), name)
        }
        assertEquals(3, holder.javaClass.getMethod("open").invoke(holder))
    }
}
