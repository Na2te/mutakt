package dev.mutakt.compiler

import org.junit.jupiter.api.Assertions.assertEquals
import org.jetbrains.kotlin.config.KotlinCompilerVersion
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.security.MessageDigest
import java.util.HexFormat

/** 컴파일러가 변이 범위를 카탈로그 옆 `scope.tsv`에 남기는지 봄. */
class ScopeRecordTest {
    @Test
    fun skippedRangesContainOnlyConsecutivePositiveSourceLines() {
        val record = ScopeRecord()
        record.skippedLines("Sample.kt", "empty", "size_limit", sequenceOf(-1, 0))
        record.skippedLines("Sample.kt", "f", "size_limit", sequenceOf(5, 1, 0, 2, 2, -1, 4, 8))

        assertEquals(listOf(
            "skipped_range\tSample.kt\t1\tf\treason=size_limit;end_line=2",
            "skipped_range\tSample.kt\t4\tf\treason=size_limit;end_line=5",
            "skipped_range\tSample.kt\t8\tf\treason=size_limit;end_line=8",
        ), record.render().lineSequence().drop(1).filter { it.isNotEmpty() }.toList())
    }

    @Test
    fun appendingWithoutAnEarlierRecordWritesTheHeaderExactlyOnce(@TempDir dir: File) {
        val target = dir.resolve("nested/$SCOPE_FILE_NAME")
        ScopeFile.append(target, "source", "First.kt")
        ScopeFile.append(target, "source", "Second.kt")
        assertEquals(listOf(
            "kind\tfile\tline\tname\tdetail",
            "source\tFirst.kt\t-\t-\t-",
            "source\tSecond.kt\t-\t-\t-",
        ), target.readLines())
    }

    @Test
    fun manifestIdentifiesBothFilesFromTheLatestCompilation(@TempDir dir: File) {
        val catalog = dir.resolve("mutants.tsv")
        val scope = dir.resolve("scope.tsv")
        val manifest = dir.resolve("scope.sha256")
        manifest.writeText("stale\n")
        fun digest(file: File) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(file.readBytes()))

        for (source in listOf("fun add(value: Int) = value + 1", "fun allowed() = false")) {
            compile(source, catalog)
            val expected = listOf("catalog\t${digest(catalog)}", "scope\t${digest(scope)}")
            assertTrue(manifest.readLines() == expected, "The manifest must identify the current catalog and scope")
        }
    }

    @Test
    fun `literal string switches retain the reasons for omitted smart cast comparisons`(@TempDir dir: File) {
        val source = """
            fun bySubject(text: String?): Int = when (text) {
                null -> 0
                "empty" -> 1
                "a" -> 2
                "b" -> 3
                else -> text.length
            }
            fun byCondition(text: String?): Int = when {
                text == null -> 0
                text == "empty" -> 1
                text == "a" -> 2
                text == "b" -> 3
                else -> text.length
            }
            fun control(text: String?): Int = when (text) { null -> 0; "empty" -> 1; else -> 2 }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val compiled = compile(source, catalog)
        for ((input, expected) in listOf(null to 0, "empty" to 1, "a" to 2, "b" to 3, "else" to 4)) {
            assertEquals(expected, compiled.call("bySubject", input))
            assertEquals(expected, compiled.call("byCondition", input))
        }
        val reasons = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }
            .filter { it[0] == "smart_cast_skipped" && it[3] == "NegateEquality" }
            .map { it[2].toInt() to it[4] }
        assertEquals((2..5).map { it to "column=5" } + (9..12).map { it to "column=10" }, reasons)
        assertEquals(listOf(15, 15), MutantCatalog.read(catalog).filter { it.operator == "NegateEquality" }.map { it.line })
    }

    @Test
    fun `a suppressed literal when subject records its declaration and source range`(@TempDir dir: File) {
        val source = """
            fun subject(x: Int) = when (@Suppress("mutakt") val code = x + 1) {
                2 -> 7
                3 -> 8
                else -> -1
            }
            fun plain(x: Int) = when (val code = x + 1) { 2 -> 7; 3 -> 8; else -> -1 }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val compiled = compile(source, catalog)
        for (x in 0..3) assertEquals(compiled.call("plain", x), compiled.call("subject", x))
        val scope = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }.filter { it[3] == "variable code" }
        assertEquals(listOf("suppressed", "skipped_range"), scope.map { it[0] })
        assertEquals(listOf("1", "1"), scope.map { it[2] })
        assertEquals("reason=suppressed;column=49;end_line=1;end_column=64", scope.last()[4])
        assertEquals(listOf(6), MutantCatalog.read(catalog).filter { it.operator == "ReplaceArithmetic" }.map { it.line })
    }

    @Test
    fun `scope file lists operators, sources, suppressed and size-limited code`(@TempDir dir: File) {
        val catalog = File(dir, "catalog/mutants.tsv")
        val scope = File(dir, "catalog/$SCOPE_FILE_NAME")
        catalog.parentFile.mkdirs()
        // 이전 빌드가 남긴 기록. 새로 컴파일하면 덮어써야 함.
        scope.writeText("stale\n")
        val source = "fun isAdult(age: Int) = age >= 18\n" +
            "@Suppress(\"mutakt\") fun s(x: Int) = x > 1\n" +
            "fun big(x: Int): Int {\nvar c = 0\n" +
            (0 until 1000).joinToString("\n") { if (it == 700) "\nif (x < 700) c++" else "if (x < $it) c++" } +
            "\nreturn c\n}"
        compile(source, catalog)

        val rows = scope.readLines()
        assertEquals("kind\tfile\tline\tname\tdetail", rows.first())
        val path = rows.first { it.startsWith("source\t") }.split('\t')[1]
        val table = rows.drop(1).map { it.split('\t') }
        assertEquals(
            listOf("NegateComparison", "ConditionalBoundary", "NegateEquality", "ReplaceArithmetic", "RemoveBooleanNegation",
                "RemoveUnitCall", "ReplaceLogical", "TrueReturn", "FalseReturn", "ZeroReturn", "NullReturn"),
            table.filter { it[0] == "operator" }.map { it[3] },
        )
        assertEquals(listOf(listOf("kotlin", "-", "-", KotlinCompilerVersion.VERSION, "-")), table.filter { it[0] == "kotlin" })
        assertEquals(listOf(listOf("source", path, "-", "-", "included")), table.filter { it[0] == "source" })
        assertEquals(listOf(listOf("suppressed", path, "2", "function s", "-")), table.filter { it[0] == "suppressed" })
        // 505행부터 생략됨. 705행은 빈 줄이고, 마지막 지점은 1006행의 return임.
        assertEquals(
            listOf(listOf("size_limit", path, "3", "function big", "mutated=500;points=1001;first_skipped_line=505")),
            table.filter { it[0] == "size_limit" },
        )
        assertEquals(listOf(
            listOf("505", "reason=size_limit;end_line=704"),
            listOf("706", "reason=size_limit;end_line=1006"),
        ), table.filter { it[0] == "skipped_range" && it[3] == "function big" }.map { listOf(it[2], it[4]) })
        assertFalse(rows.any { it == "stale" })
    }

    @Test
    fun `suppressed expressions retain the precise multiline extent`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        compile("""
            fun f(n: Int) = @Suppress("mutakt") (
                n > 0
            ) || n < -1
        """.trimIndent(), catalog)
        val rows = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }
        val range = rows.single { it[0] == "skipped_range" && it[3] == "expression" }
        assertEquals("1", range[2])
        assertEquals("reason=suppressed;column=37;end_line=3;end_column=1", range[4])
    }

    @Test
    fun `an excluded source is recorded and a run without skipped code leaves only the facts`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        compile("fun isAdult(age: Int) = age >= 18", catalog, exclude = listOf(compileRoot.toFile()))

        val table = File(dir, SCOPE_FILE_NAME).readLines().drop(1).map { it.split('\t') }
        assertEquals(listOf(listOf("source", "excluded")), table.filter { it[0] == "source" }.map { listOf(it[0], it[4]) })
        assertEquals(emptyList<List<String>>(), table.filter { it[0] == "suppressed" || it[0] == "size_limit" || it[0] == "bytecode_fallback" })
    }

    @Test
    fun `an empty record is only the header and values are escaped`(@TempDir dir: File) {
        val target = File(dir, "x/$SCOPE_FILE_NAME")
        ScopeRecord().write(target)
        assertEquals("kind\tfile\tline\tname\tdetail\n", target.readText())

        val record = ScopeRecord()
        record.add("source", "a\\b\tc\nd\re", 3, "n", "d")
        record.write(target)
        assertEquals("kind\tfile\tline\tname\tdetail\nsource\ta\\\\b\\tc\\nd\\re\t3\tn\td\n", target.readText())

        ScopeFile.append(target, "bytecode_fallback", "", 0, "BigKt.big(I)I", "bytes=70123;removed=37")
        assertEquals("bytecode_fallback\t\t0\tBigKt.big(I)I\tbytes=70123;removed=37", target.readLines().last())
    }
}
