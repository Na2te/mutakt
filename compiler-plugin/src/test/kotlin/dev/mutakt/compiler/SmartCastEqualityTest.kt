package dev.mutakt.compiler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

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
        )
        val strings = listOf(null, "a", "b")
        assertMatchesHandEdits(
            dir, source, edits,
            mapOf(
                "label" to listOf(null, 3), "describe" to listOf(null, 404, 200), "pick" to listOf(null, "A", "B", "D"),
                "member" to strings, "len" to listOf(null, "abc"), "five" to listOf(null, 5, 6, 7),
                "safeLength" to strings, "orDefault" to strings, "template" to strings, "edited" to listOf(null, 3),
            ),
        )

        // 뺀 비교마다 줄과 열이 남음. `five`는 주제 변수가 `x`의 별칭이라 두 키 모두 뺌.
        val skipped = File(dir, SCOPE_FILE_NAME).readLines().drop(1).map { it.split('\t') }
            .filter { it[0] == "smart_cast_skipped" }.map { it[2].toInt() to it[3] }
        assertEquals(
            listOf(3, 4, 5, 6, 7, 8, 8).map { it to "NegateEquality" },
            skipped.sortedBy { it.first },
        )
    }
}
