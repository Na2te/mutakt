package dev.mutakt.compiler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Duration

/**
 * 스마트 캐스트로 널이 아니라고 컴파일한 값을 읽는 `==`는 뒤집지 않고 `smart_cast_skipped`로 남기는지 봄.
 *
 * 뒤집은 변이체는 `null`을 언박싱·멤버 호출·enum 분기로 보내 NPE를 냄. 같은 비교를 손으로 고친 소스는 스마트 캐스트가
 * 없어 `"count=null"`처럼 다른 값을 냄. `null`을 그대로 다루는 `?.`·`?:`·문자열 템플릿만 쓰면 손으로 고친 것과 같아 남김.
 */
class SmartCastEqualityTest {
    @Test
    fun `equalities feeding a smart cast get no NegateEquality and the rest match the hand edit`(@TempDir dir: File) {
        val source = """
            enum class E { A, B, C, D }
            class Box(val p: String?)
            fun label(count: Int?): String = if (count != null) "count=${'$'}count" else "none"
            fun describe(code: Int?): String = if (code == 404) "missing: ${'$'}code" else "other"
            fun pick(name: String?): String = name?.let { E.valueOf(it) }.let { ne -> if (ne == E.D) when (ne) { E.D -> "d"; else -> "abc" } else "none" }
            fun member(s: String?): String = if (s == "a") "in:" + s.hashCode() else "out"
            fun len(p: String?): String = Box(p).let { b -> if (b.p != null) "len=" + b.p.length else "none" }
            fun five(x: Int?): String = when (x) { 5 -> "five:" + (x + 1); 6 -> "six"; else -> "other" }
            fun safeLength(s: String?): String = if (s == "a") "in:" + s?.length else "out"
            fun orDefault(s: String?): String = if (s == "a") "in:" + (s ?: "dflt") else "out"
            fun template(s: String?): String = if (s != null) "in:${'$'}s" else "out"
            fun edited(count: Int?): String = if (count == null) "count=${'$'}count" else "none"
            fun length(key: String?): Int = when (key) { "a" -> key.length; "bb" -> key.length; "ccc" -> key.length; else -> 0 }
        """.trimIndent()
        // `pick` 안쪽 `when`의 주제는 이미 `E`라 그 키는 뒤집음.
        val edits = mapOf(
            ("pick" to "NegateEquality") to
                """fun pick_NegateEquality(name: String?): String = name?.let { E.valueOf(it) }.let { ne -> if (ne == E.D) (if (ne != E.D) "d" else "abc") else "none" }""",
            ("five" to "ReplaceArithmetic") to
                """fun five_ReplaceArithmetic(x: Int?): String = when (x) { 5 -> "five:" + (x - 1); 6 -> "six"; else -> "other" }""",
            ("safeLength" to "NegateEquality") to
                """fun safeLength_NegateEquality(s: String?): String = if (s != "a") "in:" + s?.length else "out"""",
            ("orDefault" to "NegateEquality") to
                """fun orDefault_NegateEquality(s: String?): String = if (s != "a") "in:" + (s ?: "dflt") else "out"""",
            ("template" to "NegateEquality") to
                """fun template_NegateEquality(s: String?): String = if (s == null) "in:${'$'}s" else "out"""",
            ("edited" to "NegateEquality") to
                """fun edited_NegateEquality(count: Int?): String = if (count != null) "count=${'$'}count" else "none"""",
            ("length" to "ZeroReturn") to """fun length_ZeroReturn(key: String?): Int = 0""",
        )
        val strings = listOf(null, "a", "b")
        assertMatchesHandEdits(
            dir, source, edits,
            mapOf(
                "label" to listOf(null, 3), "describe" to listOf(null, 404, 200), "pick" to listOf(null, "A", "B", "D"),
                "member" to strings, "len" to listOf(null, "abc"), "five" to listOf(null, 5, 6, 7),
                "safeLength" to strings, "orDefault" to strings, "template" to strings, "edited" to listOf(null, 3),
                "length" to listOf(null, "a", "bb", "ccc", "other"),
            ),
        )

        // five의 일반 비교 두 개와 서로 다른 해시 세 개로 switch가 되는 length의 비교 세 개를 각각 기록함.
        val skipped = File(dir, SCOPE_FILE_NAME).readLines().drop(1).map { it.split('\t') }
            .filter { it[0] == "smart_cast_skipped" }.map { it[2].toInt() to it[3] }
        assertEquals(
            listOf(3, 4, 5, 6, 7, 8, 8, 13, 13, 13).map { it to "NegateEquality" },
            skipped.sortedBy { it.first },
        )
    }

    @Test
    fun `a property read through a smart-cast receiver gets no NegateEquality`(@TempDir dir: File) {
        // `b == null`을 거른 뒤 `b.n`의 receiver는 `b`를 `Box`로 캐스트한 식임. 이 캐스트 때문에 `b.n`의 경로를 못 찾던
        // 때는 `b.n != null`을 뒤집어 `Box(null)`에서 NPE가 났고, 손으로 `== null`로 고친 소스는 `"0"`을 냄.
        val source = """
            class Box(val n: Int?)
            class Outer(val box: Box?)
            fun show(s: String?): String = s?.let { Box(it.toIntOrNull()) }.let { b -> if (b == null) "no box" else if (b.n != null) b.n.hashCode().toString() else "0" }
            fun deep(s: String?): String = s?.let { Outer(if (it.isEmpty()) null else Box(it.toIntOrNull())) }.let { o -> if (o == null) "none" else if (o.box == null) "no box" else if (o.box.n != null) o.box.n.hashCode().toString() else "0" }
            fun edited(s: String?): String = s?.let { Box(it.toIntOrNull()) }.let { b -> if (b == null) "no box" else if (b.n == null) "n=${'$'}{b.n}" else "none" }
        """.trimIndent()
        // `edited`의 `b.n`은 어디서도 캐스트되지 않아 그 비교는 뒤집음.
        val edits = mapOf(
            ("edited" to "NegateEquality") to
                """fun edited_NegateEquality(s: String?): String = s?.let { Box(it.toIntOrNull()) }.let { b -> if (b == null) "no box" else if (b.n != null) "n=${'$'}{b.n}" else "none" }""",
        )
        assertMatchesHandEdits(
            dir, source, edits,
            mapOf("show" to listOf(null, "x", "0", "3"), "deep" to listOf(null, "", "x", "3"), "edited" to listOf(null, "x", "3")),
        )

        val skipped = File(dir, SCOPE_FILE_NAME).readLines().drop(1).map { it.split('	') }
            .filter { it[0] == "smart_cast_skipped" }.map { it[2].toInt() }
        assertEquals(listOf(3, 3, 4, 4, 4, 5), skipped.sorted())
    }

    @Test
    fun `a value read through !!, a smart-cast alias or a safe call gets no NegateEquality`(@TempDir dir: File) {
        // `b!!.n`·`val c = b`(`b`는 캐스트됨)·`val c = b!!`·`b?.n`의 경로를 못 찾던 때는 이 비교를 뒤집어 `Box(null)`에서
        // NPE가 났음. 손으로 `== null`로 고친 소스는 캐스트가 없어 `"0"`을 내거나(`Any?.hashCode()`) 컴파일되지 않음.
        val source = """
            class Box(val n: Int?)
            class Holder(val box: Box)
            fun bang(s: String?): String = s?.let { Box(it.toIntOrNull()) }.let { b -> if (b!!.n != null) b.n.hashCode().toString() else "none" }
            fun nested(s: String?): String = s?.let { Holder(Box(it.toIntOrNull())) }.let { o -> if (o!!.box.n != null) o.box.n.hashCode().toString() else "none" }
            fun bangAlias(s: String?): String = s?.let { Box(it.toIntOrNull()) }.let { b -> val c = b; if (c!!.n != null) b.n.hashCode().toString() else "none" }
            fun alias(s: String?): String = s?.let { Box(it.toIntOrNull()) }.let { b -> if (b == null) "no box" else { val c = b; if (b.n != null) c.n.hashCode().toString() else "none" } }
            fun reverse(s: String?): String = s?.let { Box(it.toIntOrNull()) }.let { b -> if (b == null) "no box" else { val c = b; if (c.n != null) b.n.hashCode().toString() else "none" } }
            fun whenAlias(s: String?): String = s?.let { Box(it.toIntOrNull()) }.let { b -> if (b == null) "no box" else when (val c = b) { else -> if (b.n != null) c.n.hashCode().toString() else "none" } }
            fun bangInit(s: String?): String = s?.let { Box(it.toIntOrNull()) }.let { b -> val c = b!!; if (b.n != null) c.n.hashCode().toString() else "none" }
            fun safeSmart(s: String?): String = s?.let { Box(it.toIntOrNull()) }.let { b -> if (b == null) "no box" else if (b?.n != null) b.n.hashCode().toString() else "none" }
            fun safe(s: String?): String = s?.let { Box(it.toIntOrNull()) }.let { b -> if (b?.n != null) b.n.hashCode().toString() else "none" }
            fun bangOnly(x: Int?): String = if (x!! != null) "in" else "out"
            fun safeOnly(s: String?): String = s?.let { Box(it.toIntOrNull()) }.let { b -> if (b?.n != null) "some" else "none" }
        """.trimIndent()
        // 비교하는 값 자체의 `!!`는 `null`일 수 없고, `safeOnly`의 `b.n`은 어디서도 캐스트되지 않아 둘은 뒤집음.
        val edits = mapOf(
            ("bangOnly" to "NegateEquality") to
                """fun bangOnly_NegateEquality(x: Int?): String = if (x!! == null) "in" else "out"""",
            ("safeOnly" to "NegateEquality") to
                """fun safeOnly_NegateEquality(s: String?): String = s?.let { Box(it.toIntOrNull()) }.let { b -> if (b?.n == null) "some" else "none" }""",
        )
        val boxes = listOf(null, "x", "3")
        assertMatchesHandEdits(
            dir, source, edits,
            listOf("bang", "nested", "bangAlias", "alias", "reverse", "whenAlias", "bangInit", "safeSmart", "safe", "safeOnly")
                .associateWith { boxes } + ("bangOnly" to listOf(null, 3)),
        )

        // `b == null`을 거르는 함수는 그 비교도 뺌(`b`가 캐스트됨).
        val skipped = File(dir, SCOPE_FILE_NAME).readLines().drop(1).map { it.split('\t') }
            .filter { it[0] == "smart_cast_skipped" }.map { it[2].toInt() }
        assertEquals(listOf(3, 4, 5, 6, 6, 7, 7, 8, 8, 9, 10, 10, 11), skipped.sorted())
    }

    @Test
    fun `a comparison whose truth makes its safe-call receiver or contract argument non-null gets no NegateEquality`(@TempDir dir: File) {
        // `s?.length == 3`·`p?.n != null`이 참이면 `s`·`p`도 `null`이 아니라 K2가 캐스트하고, `isNullOrEmpty`는 계약으로
        // `s`를 캐스트함. 이 비교를 뒤집던 때는 `null`에서 NPE가 났고, 손으로 고친 소스는 `Any?.hashCode()`로 `"0"`을 냄.
        val source = """
            data class Pkg(val n: Int?)
            fun lengthHash(s: String?): String = if (s?.length == 3) s.hashCode().toString() else "0"
            fun safeValue(s: String?): String = s?.let { Pkg(it.toIntOrNull()) }.let { p -> if (p?.n != null) p.hashCode().toString() else "0" }
            fun safeRead(s: String?): String = Pkg(s?.toIntOrNull()).let { p -> if (p.n?.inc() != null) p.n.hashCode().toString() else "0" }
            fun contract(s: String?): String = if (s.isNullOrEmpty() == false) s.hashCode().toString() else "0"
            fun lengthOnly(s: String?): String = if (s?.length == 3) "three" else "other"
            fun blank(s: String?): String = if (s.isNullOrEmpty() == false) "some" else "none"
        """.trimIndent()
        // 캐스트한 값을 읽지 않는 `lengthOnly`·`blank`는 뒤집음. `?.`가 안에서 하는 `tmp` 캐스트는 receiver 캐스트로 세지 않음.
        val edits = mapOf(
            ("lengthOnly" to "NegateEquality") to
                """fun lengthOnly_NegateEquality(s: String?): String = if (s?.length != 3) "three" else "other"""",
            ("blank" to "NegateEquality") to
                """fun blank_NegateEquality(s: String?): String = if (s.isNullOrEmpty() != false) "some" else "none"""",
        )
        val strings = listOf(null, "", "abc", "ab", "3")
        assertMatchesHandEdits(
            dir, source, edits,
            listOf("lengthHash", "safeValue", "safeRead", "contract", "lengthOnly", "blank").associateWith { strings },
        )

        val skipped = File(dir, SCOPE_FILE_NAME).readLines().drop(1).map { it.split('\t') }
            .filter { it[0] == "smart_cast_skipped" }.map { it[2].toInt() }
        assertEquals(listOf(2, 3, 4, 5), skipped.sorted())
    }

    @Test
    fun `aliases safe casts and negated contracts retain the hand-edited behavior`(@TempDir dir: File) {
        val source = """
            fun kind(x: String): String = "text"
            fun kind(x: Any?): String = "other-type"
            fun alias(s: String?): String { val n = s?.length; return if (n == 3) s.hashCode().toString() else "out" }
            fun narrowed(x: Any?): String = if ((x as? String) != null) kind(x) else "out"
            fun narrowedNonNull(x: Any): String = if ((x as? String) != null) kind(x) else "out"
            fun boolAlias(s: String?): String { val empty = s.isNullOrEmpty(); return if (empty == false) s.hashCode().toString() else "out" }
            fun negated(s: String?): String = if ((!s.isNullOrEmpty()) == true) s.hashCode().toString() else "out"
            fun control(s: String?): String { val n = s?.length; return if (n == 3) "three" else "other" }
            fun typeControl(x: Any?): String = if ((x as? String) != null) "text" else "other"
            fun negationControl(s: String?): String = if (!s.isNullOrEmpty()) "text" else "other"
        """.trimIndent()
        val edited = compile(source.replace("== 3", "!= 3").replace("!= null", "== null")
            .replace("== false", "!= false").replace("== true", "!= true")
            .replace("if (!s.isNullOrEmpty())", "if (s.isNullOrEmpty())"), enabled = false)
        val catalog = File(dir, "mutants.tsv")
        val instrumented = compile(source, catalog)
        val probes = mapOf(3 to ("alias" to null), 4 to ("narrowed" to 42), 5 to ("narrowedNonNull" to 42),
            6 to ("boolAlias" to null), 7 to ("negated" to null), 8 to ("control" to null), 9 to ("typeControl" to 42),
            10 to ("negationControl" to null))
        val differences = mutableListOf<String>()
        val mutants = MutantCatalog.read(catalog).filter { it.operator in setOf("NegateEquality", "RemoveBooleanNegation") }
        try {
            for (mutant in mutants) {
                val (name, input) = probes.getValue(mutant.line)
                activeMutant = mutant.id
                val expected = edited.outcome(name, input)
                val actual = instrumented.outcome(name, input)
                if (actual != expected) differences += "$name ${mutant.operator}: expected $expected, got $actual"
            }
        } finally {
            activeMutant = dev.mutakt.runtime.MutantSwitch.NO_MUTANT
        }
        assertEquals(emptyList<String>(), differences)
        assertEquals(listOf(8, 9), mutants.filter { it.operator == "NegateEquality" }.map { it.line }.sorted())
        assertEquals(listOf(10), mutants.filter { it.operator == "RemoveBooleanNegation" }.map { it.line })
        val skips = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }.filter { it[0] == "smart_cast_skipped" }
        assertEquals((3..7).toSet(), skips.filter { it[3] == "NegateEquality" }.map { it[2].toInt() }.toSet())
        assertEquals(listOf(7), skips.filter { it[3] == "RemoveBooleanNegation" }.map { it[2].toInt() })
    }

    @Test
    fun `a chain of values each passed twice to a call compiles in linear time`(@TempDir dir: File) {
        // 일반 함수의 인자까지 경로를 따라가던 때는 `v29`의 비교 하나에 같은 초기화 식을 2^29번 봐서 55초를 넘겼음.
        val links = 40
        val source = buildString {
            appendLine("private fun combine(a: Int, b: Int): Int = a xor b")
            appendLine("fun equal(x: Int): Boolean {")
            appendLine("    val v1 = combine(x, x)")
            for (i in 2..links) appendLine("    val v$i = combine(v${i - 1}, v${i - 1})")
            appendLine("    return v$links == 0")
            appendLine("}")
        }
        // 첫 컴파일의 JIT·클래스 로딩 시간을 재지 않게 먼저 한 번 컴파일함.
        compile(source.replace("v$links == 0", "true"), File(dir, "warmup.tsv"))
        val catalog = File(dir, "mutants.tsv")
        assertTimeoutPreemptively(Duration.ofSeconds(10)) { compile(source, catalog) }

        // 비교는 스마트 캐스트와 무관해 그대로 뒤집음.
        val equality = MutantCatalog.read(catalog).filter { it.operator == "NegateEquality" }.map { it.line }
        assertEquals(listOf(links + 3), equality)
    }
}
