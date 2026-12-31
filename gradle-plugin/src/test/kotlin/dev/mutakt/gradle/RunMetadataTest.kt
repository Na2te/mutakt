package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File

class RunMetadataTest {
    private fun row(id: String, verdict: String) = listOf(id, "Op", "/src/A.kt", "1", verdict, "1")

    private fun catalogRow(id: String) = listOf(id, "Op", "/src/A.kt", "1", "1").joinToString("\t")

    private fun catalogFile(rows: List<String>) = listOf(CATALOG_HEADER) + rows

    private fun relation(catalog: List<String>, rows: List<List<String>>, reason: String? = null) =
        reportRelationship(TaskCatalog.parse(catalogFile(catalog.map(::catalogRow))), rows, reason).entries.toMap()

    @Test
    fun `report rows must have real positions and name the catalog's source point`() {
        fun reason(catalog: List<String>?, rows: List<List<String>>) =
            reportRelationship(catalog?.let(TaskCatalog::parse), rows, null).entries.toMap().getValue("score_unavailable_reason")
        val catalog = catalogFile(listOf(catalogRow(":#0")))
        assertEquals("", reason(catalog, listOf(row(":#0", "KILLED"))))
        assertEquals("", reason(catalogFile(listOf(":#0\tOp\t/src/A.kt\t+1\t01")), listOf(row(":#0", "KILLED"))))
        assertEquals("catalog is missing", reason(null, listOf(row(":#0", "KILLED"))))
        // Blank or non-numeric positions, operator or file are malformed even when the row has six fields.
        assertTrue("malformed" in reason(catalog, listOf(listOf(":#0", "Op", "/src/A.kt", "x", "KILLED", "1"))))
        assertTrue("malformed" in reason(catalog, listOf(listOf(":#0", "Op", "/src/A.kt", "1", "KILLED", ""))))
        assertTrue("malformed" in reason(catalog, listOf(listOf(":#0", "Op", "/src/A.kt", "0", "KILLED", "1"))))
        assertTrue("malformed" in reason(catalog, listOf(listOf(":#0", "", "/src/A.kt", "1", "KILLED", "1"))))
        assertTrue("malformed" in reason(catalog, listOf(listOf(":#0", "Op", " ", "1", "KILLED", "1"))))
        // The same ID from a different source point or operator is not this catalog's mutant.
        assertEquals("1 report rows name a different source point than the catalog", reason(catalog, listOf(listOf(":#0", "Op", "/src/B.kt", "1", "KILLED", "1"))))
        assertTrue("different source point" in reason(catalog, listOf(listOf(":#0", "Other", "/src/A.kt", "1", "KILLED", "1"))))
        assertTrue("different source point" in reason(catalog, listOf(listOf(":#0", "Op", "/src/A.kt", "2", "KILLED", "1"))))
        assertTrue("different source point" in reason(catalog, listOf(listOf(":#0", "Op", "/src/A.kt", "1", "KILLED", "2"))))
    }

    @Test
    fun `an invalid catalog never gets a percentage even for well shaped rows`() {
        fun reason(catalog: List<String>, rows: List<List<String>> = listOf(row(":#0", "KILLED"))) =
            reportRelationship(TaskCatalog.parse(catalog), rows, null).entries.toMap().getValue("score_unavailable_reason")
        val good = catalogRow(":#0")
        assertTrue("invalid mutant id" in reason(catalogFile(listOf(catalogRow(":#00"))), listOf(row(":#00", "KILLED"))))
        assertTrue("invalid header" in reason(listOf("id\toperator\tfile\tcolumn\tline", good)))
        assertTrue("invalid header" in reason(listOf(good)))
        assertTrue("exactly 5 fields" in reason(catalogFile(listOf("$good\textra"))))
        assertTrue("line must be" in reason(catalogFile(listOf(":#0\tOp\t/src/A.kt\t0\t1"))))
        assertTrue("file is blank" in reason(catalogFile(listOf(":#0\tOp\t\t1\t1"))))
        // Duplicate IDs are caught even when nothing was judged.
        assertTrue("duplicate mutant id :#0" in reason(catalogFile(listOf(good, good)), emptyList()))
        assertTrue("duplicate mutant id :#0" in reason(catalogFile(listOf(good, good))))
    }

    @Test
    fun emptyAndMalformedReportsCannotBeScoredAgainstAPopulatedCatalog() {
        val catalog = listOf(":#0")
        val empty = relation(catalog, emptyList())
        assertEquals("unavailable", empty["score"])
        assertEquals("no mutants judged", empty["score_unavailable_reason"])
        assertEquals("1", empty["unjudged_mutants"])

        val malformed = relation(catalog, listOf(emptyList()))
        assertEquals("unavailable", malformed["score"])
        assertEquals("1 report rows are malformed or have an unknown verdict", malformed["score_unavailable_reason"])
        assertEquals("1", malformed["unjudged_mutants"])
    }

    @Test
    fun `no mutants is not full coverage and has no score`() {
        val relation = relation(emptyList(), emptyList())
        assertEquals("unavailable", relation["score"])
        assertTrue("not 100% coverage" in relation.getValue("score_unavailable_reason"))
    }

    @Test
    fun `not judged reason explains the missing score`() {
        val relation = relation(listOf(":#0", ":#1", ":#2"), emptyList(), "no test classes found")
        assertEquals("unavailable", relation["score"])
        assertEquals("not judged: no test classes found", relation["score_unavailable_reason"])
        assertEquals("3", relation["unjudged_mutants"])
    }

    @Test
    fun `unresolved results and unjudged catalog mutants withhold the score`() {
        val unresolved = relation(listOf(":#0", ":#1"), listOf(row(":#0", "KILLED"), row(":#1", "CRASHED")))
        assertEquals("unavailable", unresolved["score"])
        assertEquals("1 unresolved results", unresolved["score_unavailable_reason"])
        assertEquals("CRASHED=1,KILLED=1", unresolved["verdicts"])
        val missing = relation(listOf(":#0", ":#1", ":#2"), listOf(row(":#0", "KILLED"), row(":#1", "SURVIVED")))
        assertEquals("unavailable", missing["score"])
        assertEquals("1 catalog mutants have no report row", missing["score_unavailable_reason"])
    }

    @Test
    fun `a report that does not match the catalog identities never gets a percentage`() {
        val unknownVerdict = relation(listOf(":#0"), listOf(row(":#0", "MAYBE")))
        assertEquals("unavailable", unknownVerdict["score"])
        assertTrue("unknown verdict" in unknownVerdict.getValue("score_unavailable_reason"))
        val malformed = relation(listOf(":#0"), listOf(listOf(":#0", "Op")))
        assertEquals("unavailable", malformed["score"])
        // Same row count as the catalog, but the IDs differ: a count comparison would call this complete.
        val otherId = relation(listOf(":#0", ":#1"), listOf(row(":#0", "KILLED"), row(":#3", "KILLED")))
        assertEquals("unavailable", otherId["score"])
        assertEquals("1", otherId["unlisted_report_rows"])
        val duplicate = relation(listOf(":#0", ":#1"), listOf(row(":#0", "KILLED"), row(":#0", "KILLED")))
        assertEquals("unavailable", duplicate["score"])
        assertEquals("1 duplicate report rows", duplicate["score_unavailable_reason"])
        val extra = relation(listOf(":#0"), listOf(row(":#0", "KILLED"), row(":#1", "KILLED")))
        assertEquals("unavailable", extra["score"])
    }

    @Test
    fun `a complete report scores caught mutants rounded down`() {
        val relation = relation(listOf(":#0", ":#1", ":#2"), listOf(row(":#0", "KILLED"), row(":#1", "TIMED_OUT"), row(":#2", "SURVIVED")))
        assertEquals("66%", relation["score"])
        assertEquals("", relation["score_unavailable_reason"])
    }

    @Test
    fun `paths outside the project are not recorded`(@TempDir dir: File) {
        val project = File(dir, "project")
        assertEquals("build/mutakt/report.tsv", projectRelativePath(File(project, "build/mutakt/report.tsv"), project))
        assertEquals("build/x", projectRelativePath(File(project, "sub/../build/x"), project))
        assertEquals(METADATA_EXTERNAL, projectRelativePath(File(dir, "other/report.tsv"), project))
        assertEquals(METADATA_EXTERNAL, projectRelativePath(File(project, "../escape.tsv"), project))
        assertEquals(METADATA_EXTERNAL, projectRelativePath(File(project.path + "-sibling/report.tsv"), project))
        assertEquals(METADATA_UNKNOWN, projectRelativePath(File(project, "a"), null))
        // A different drive cannot be made relative; it must not leak as an absolute path.
        val otherDrive = File("Z:\\elsewhere\\report.tsv")
        if (File.separatorChar == '\\') assertEquals(METADATA_EXTERNAL, projectRelativePath(otherDrive, project))
    }

    @Test
    fun `scope entries label unknown facts and keep catalog coverage apart from source coverage`(@TempDir dir: File) {
        val entries = scopeEntries(listOf("A", "B", "A"), listOf(File(dir, "build")), dir, "debug", ":core", "Windows 11", null, "UTF-8").toMap()
        assertEquals("A=2,B=1", entries["operators_in_catalog"])
        assertEquals("build", entries["excluded_roots"])
        assertEquals("debug", entries["variant"])
        assertEquals(":core", entries["target_project"])
        assertEquals(METADATA_UNKNOWN, entries["native_encoding"])
        for (key in listOf("operator_contract", "suppressed_declarations", "compiler_skipped_code", "source_coverage")) {
            assertTrue(entries.getValue(key).startsWith("unknown"), key)
        }
        assertEquals("none", scopeEntries(emptyList(), emptyList(), dir, null, null, null, null, "UTF-8").toMap()["operators_in_catalog"])
        val lines = scopeSummaryLines(mapOf("operators_in_catalog" to "A=2", "os_name" to "recorded host"))
        assertTrue("operators with mutants A=2" in lines[0] && "excluded (intentional) unknown" in lines[0], lines.toString())
        assertTrue("catalog coverage only" in lines[1])
        assertTrue("mutakt: scope: task unknown, source project unknown, variant unknown" in lines)
        val previous = mapOf("task" to ":lib:mutate", "target_project" to "none", "variant" to "none")
        assertTrue("mutakt: scope: task :lib:mutate, source project :lib, variant none" in scopeSummaryLines(previous))
        assertEquals(
            "mutakt: environment: test Java unknown, host OS recorded host, execution unknown, " +
                "native encoding unknown, log charset setting unknown",
            lines.single { it.startsWith("mutakt: environment:") },
        )
    }

    @Test
    fun scoringRequiresTheCatalogFileForTheReportedMutant(@TempDir dir: File) {
        val catalog = dir.resolve("mutants.tsv")
        val rows = listOf(row(":#0", "KILLED"))
        fun score(file: File?) = reportRelationship(file.readTaskCatalog(), rows, null).entries.toMap().getValue("score")

        assertEquals("unavailable", score(null))
        assertEquals("unavailable", score(dir))
        assertEquals("unavailable", score(catalog))
        catalog.writeText(catalogFile(listOf(catalogRow(":#0"))).joinToString("\n"))
        assertEquals("100%", score(catalog))
        catalog.writeText(catalogFile(listOf(catalogRow(":#1"))).joinToString("\n"))
        assertEquals("unavailable", score(catalog))
    }

    @Test
    fun metadataTruncationPreservesCompleteCharactersAtTheLimit() {
        val prefix = "가".repeat(METADATA_VALUE_LIMIT - 1)
        val exact = prefix + "a"
        val pair = "\uD83E\uDDEA"
        val exactWithPair = prefix.dropLast(1) + pair
        fun value(text: String) = renderRunMetadata(listOf("name" to text)).lines()[1].substringAfter('\t')

        assertEquals(exact, value(exact))
        assertEquals(exactWithPair, value(exactWithPair))
        assertEquals(exact + "...(truncated)", value(exact + "b"))
        assertEquals(exactWithPair + "...(truncated)", value(exactWithPair + "b"))
        assertEquals(prefix + "...(truncated)", value(prefix + pair))
    }

    @Test
    fun `rendering escapes control characters and bounds long values`() {
        val text = renderRunMetadata(listOf("a" to "x\ty\nz\\", "long" to "q".repeat(METADATA_VALUE_LIMIT + 50)))
        val lines = text.lines().filter { it.isNotEmpty() }
        assertEquals("key\tvalue", lines[0])
        assertEquals("a\tx\\ty\\nz\\\\", lines[1])
        assertTrue(lines[2].endsWith("...(truncated)"))
        assertTrue(lines[2].length < METADATA_VALUE_LIMIT + 50)
    }

    @Test
    fun `scope facts belong to an exact module catalog and scope pair`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv").apply { writeText("id\toperator\tfile\tline\tcolumn\n") }
        val (scope, manifest) = scopeFiles(catalog)
        fun hash(file: File) = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(file.readBytes()))
        fun status(module: String = ":lib:freeDebug") = CompilerScope.read(catalog, module).entries(emptyMap()).toMap().getValue("compiler_scope")
        fun writeScope(version: String) = scope.writeText(
            "kind\tfile\tline\tname\tdetail\nformat\t-\t-\t$version\t-\nmodule\t-\t-\t:lib:freeDebug\t-\n" +
                "catalog_sha256\t-\t-\t${hash(catalog)}\t-\noperator\t-\t-\tTrueReturn\t-\n")
        fun seal() = manifest.writeText("catalog\t${hash(catalog)}\nscope\t${hash(scope)}\n")
        assertTrue("missing" in status())
        writeScope("0")
        assertTrue("unsupported" in status())
        writeScope("1")
        assertTrue("missing" in status())
        seal()
        assertEquals("verified", status())
        assertTrue("module or variant" in status(":lib:paidDebug"))
        assertTrue("module or variant" in status(":other:freeDebug"))
        scope.appendText("source\tHidden.kt\t-\t-\tsuppressed\n")
        assertTrue("scope.sha256" in status())
        seal()
        assertEquals("verified", status())
        catalog.appendText(":lib:freeDebug#0\tTrueReturn\tSome.kt\t1\t1\n")
        assertTrue("catalog hash" in status())
        scope.writeText("invalid")
        assertTrue("header" in status())
    }

    @Test
    fun `explicit compiler skips are counted per kind and unknown when the scope is not verified`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv").apply { writeText("id\toperator\tfile\tline\tcolumn\n") }
        val (scope, manifest) = scopeFiles(catalog)
        fun hash(file: File) = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(file.readBytes()))
        fun entries() = CompilerScope.read(catalog, ":lib").entries(emptyMap()).toMap()
        fun write(vararg extra: String) {
            scope.writeText("kind\tfile\tline\tname\tdetail\nformat\t-\t-\t1\t-\nmodule\t-\t-\t:lib\t-\n" +
                "catalog_sha256\t-\t-\t${hash(catalog)}\t-\noperator\t-\t-\tTrueReturn\t-\n" + extra.joinToString("") { "$it\n" })
            manifest.writeText("catalog\t${hash(catalog)}\nscope\t${hash(scope)}\n")
        }
        write("size_limit\tA.kt\t3\tf\tmutated=0")
        val none = entries()
        assertEquals("size_limit=1,bytecode_fallback=0", none["compiler_skipped_code"])
        assertFalse("suspend_return" in none || "dispatch_skipped" in none, none.toString())

        write(
            "suspend_return\tA.kt\t5\tcolumn=9\tcallback", "suspend_return\tA.kt\t8\tcolumn=9\tcallback",
            "dispatch_skipped\tA.kt\t12\tNegateEquality\tcolumn=7;reason=declaration in dispatch",
            "smart_cast_skipped\tA.kt\t14\tcolumn=5\t-",
        )
        val some = entries()
        assertEquals("2", some["suspend_return"])
        assertEquals("1", some["dispatch_skipped"])
        assertEquals("1", some["smart_cast_skipped"])
        assertEquals("size_limit=0,bytecode_fallback=0,suspend_return=2,dispatch_skipped=1,smart_cast_skipped=1", some["compiler_skipped_code"])

        scope.appendText("tampered\n")
        val unverified = entries()
        for (key in listOf("suspend_return", "dispatch_skipped", "smart_cast_skipped", "compiler_skipped_code")) {
            assertTrue(unverified.getValue(key).startsWith("unknown"), "$key ${unverified[key]}")
        }
    }

    @Test
    fun metadataRequiresAnUnambiguousReadableCompilerScope(@TempDir dir: File) {
        val catalog = dir.resolve("mutants.tsv").apply { writeText(CATALOG_HEADER + "\n") }
        val (scope, manifest) = scopeFiles(catalog)
        fun hash(file: File) = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(file.readBytes()))
        fun metadata(module: String? = ":lib") = CompilerScope.read(catalog, module).entries(emptyMap()).toMap()
        fun entries(vararg rows: String): Map<String, String> {
            val header = listOf("kind\tfile\tline\tname\tdetail", "format\t-\t-\t1\t-",
                "module\t-\t-\t:lib\t-", "catalog_sha256\t-\t-\t${hash(catalog)}\t-")
            scope.writeText((header + rows).joinToString("\n", postfix = "\n"))
            manifest.writeText("catalog\t${hash(catalog)}\nscope\t${hash(scope)}\n")
            return metadata()
        }
        val operator = "operator\t-\t-\tTrueReturn\t-"
        val names = listOf("path\\\\name", "path\\tname", "path\\nname", "path\\rname", "pathname")
        val verified = entries(operator, *names.map { "source\t$it.kt\t-\t-\tsuppressed" }.toTypedArray())
        assertEquals("verified", verified["compiler_scope"])
        assertEquals(names.size.toString(), verified["source_files_suppressed"])
        assertEquals("unknown: scope module or variant does not match", metadata(null)["compiler_scope"])

        catalog.appendText(":lib#0\tTrueReturn\tApp.kt\t8\t5\n:lib#1\tTrueReturn\tApp.kt\t12\t5\n")
        val mixed = entries(
            operator, "source\tApp.kt\t-\t-\tincluded", "source\tOther.kt\t-\t-\texcluded",
            "source\tHidden.kt\t-\t-\tsuppressed", "suppressed\tHidden.kt\t-\tfile\t-",
            "suppressed\tApp.kt\t3\ta\t-", "suppressed\tApp.kt\t4\tb\t-",
            "partial\tApp.kt\t8\t:lib#0\tfirst;column=5", "partial\tApp.kt\t8\t:lib#0\tsecond;column=5",
            "partial\tApp.kt\t12\t:lib#1\tthird;column=5",
        )
        assertEquals("TrueReturn", mixed["operator_contract"])
        assertEquals("1", mixed["source_files_included"])
        assertEquals("1", mixed["source_files_excluded"])
        assertEquals("1", mixed["source_files_suppressed"])
        assertEquals("2", mixed["suppressed_declarations"])
        assertEquals("2", mixed["partial_mutants"])
        val verdicts = CompilerScope.read(catalog, ":lib").entries(mapOf(":lib#0" to "KILLED")).toMap()
        assertEquals("KILLED=1,NOT_JUDGED=1", verdicts["partial_verdicts"])

        val invalid = listOf(
            emptyList<String>() to "invalid compiler scope facts",
            listOf(operator, operator) to "invalid compiler scope facts",
            listOf(operator, "format\t-\t-\t1\t-") to "legacy or unsupported scope format",
            listOf(operator, "source\tApp.kt\t-\t-\tother") to "invalid compiler scope facts",
            listOf(operator, "source\ttruncated") to "invalid scope.tsv row",
            listOf(operator, "source\tApp\\q.kt\t-\t-\tincluded") to "invalid scope.tsv encoding",
            listOf(operator, "source\tApp.kt\t-\t-\ttrailing\\") to "invalid scope.tsv encoding",
        )
        for ((rows, reason) in invalid) {
            val invalidEntries = entries(*rows.toTypedArray())
            assertEquals("unknown: $reason", invalidEntries["compiler_scope"])
            assertEquals("unknown: $reason", invalidEntries["source_files_included"])
        }
        scope.writeText("")
        assertEquals("unknown: invalid scope.tsv header", metadata()["compiler_scope"])
        scope.writeBytes(byteArrayOf(0xc3.toByte()))
        val unreadable = metadata()
        assertTrue(unreadable.getValue("compiler_scope").startsWith("unknown:"))
        assertEquals(unreadable["compiler_scope"], unreadable["source_files_included"])
    }

    private fun ageProject(dir: File): SampleProject {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Age.kt", "fun adult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            class AgeTest { @Test fun adult() = assertTrue(adult(30)) }
            """,
        )
        File(dir, "build.gradle.kts").appendText("\nmutakt { testExecution.set(\"junit\") }\n")
        return sample
    }

    private fun values(file: File) = file.readLines().drop(1).filter { it.isNotEmpty() }
        .associate { it.substringBefore('\t') to it.substringAfter('\t') }

    @Test
    fun `verified scope shows only a known project relative source path`() {
        val metadata = mapOf("compiler_scope" to "verified", "target_project" to "none")
        for (file in listOf(null, "unknown", "external", "none")) {
            val lines = scopeSummaryLines(if (file == null) metadata else metadata + ("scope_file" to file))
            assertTrue(lines.any { "source project unknown" in it })
            assertFalse(lines.any { "source details in" in it })
        }
        val root = metadata + mapOf("task" to ":mutate", "scope_file" to "build/scope.tsv")
        assertTrue(scopeSummaryLines(root).any { "source details in build/scope.tsv (relative to source project :)" in it })
    }

    private fun summaryProject(dir: File): SampleProject {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText("""

            tasks.register<dev.mutakt.gradle.MutateSummaryTask>("checkSummary") {
                catalog.set(layout.projectDirectory.file("catalog.tsv"))
                report.set(layout.projectDirectory.file("report.tsv"))
                notJudged.set(layout.projectDirectory.file("reason.txt"))
                runMetadata.set(layout.projectDirectory.file("metadata.tsv"))
                failureLog.set(layout.projectDirectory.file("missing.log"))
                projectDir.set(layout.projectDirectory.asFile)
            }
        """)
        return sample
    }

    @Test
    fun `a summary cannot point users to a surviving mutant from another file`(@TempDir dir: File) {
        val sample = summaryProject(dir)
        File(dir, "catalog.tsv").writeText("$CATALOG_HEADER\n:#0\tOp\tA.kt\t1\t1\n")
        File(dir, "report.tsv").writeText(":#0\tOp\tB.kt\t1\tSURVIVED\t1\n")
        val output = sample.gradle("checkSummary").build().output
        assertTrue("score unavailable" in output && "different source point" in output, output)
        assertFalse("1 survived" in output || "B.kt:1:1" in output, output)
    }

    @Test
    fun `a summary of a truncated report never claims a perfect score`(@TempDir dir: File) {
        val sample = summaryProject(dir)
        File(dir, "catalog.tsv").writeText("$CATALOG_HEADER\n:#0\tOp\tA.kt\t1\t1\n:#1\tOp\tA.kt\t2\t1\n")
        File(dir, "report.tsv").writeText("\n:#0\tOp\tA.kt\t1\tKILLED\t1\n\n")
        File(dir, "metadata.tsv").writeText("key\tvalue\nstatus\tcompleted\nfailure_log\tmissing.log\n")

        val output = sample.gradle("checkSummary").build().output

        assertTrue("score unavailable" in output && "no report row" in output, output)
        assertFalse("score 100%" in output || "assertion failure log at" in output, output)
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["x > 0 && x <= 0", "x < y && x >= y"])
    fun `an unreachable body is excluded from the module and aggregate denominators`(
        condition: String, @TempDir dir: File,
    ) {
        val sample = SampleProject(dir, published = true)
        sample.source("src/main/kotlin/Reach.kt", """
            fun check(x: Int, y: Int): String {
                if ($condition) return if (x == 7) "seven" else "other"
                return "off"
            }
        """)
        sample.source("src/test/kotlin/ReachTest.kt", """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Test
            class ReachTest {
                @Test fun boundary() {
                    val values = listOf(Int.MIN_VALUE, -1, 0, 1, 7, Int.MAX_VALUE)
                    for (x in values) for (y in values) assertEquals("off", check(x, y))
                }
            }
        """)
        val output = sample.gradle("mutateAggregate", "-Pmutakt=true").build().output
        val results = File(dir, "build/mutakt")
        val metadata = values(File(results, "run-metadata.tsv"))
        assertEquals("4", metadata["catalog_mutants"])
        assertEquals("KILLED=4", metadata["verdicts"])
        assertEquals("100%", metadata["score"])
        val rows = File(results, "report.tsv").readLines()
        assertEquals(rows, File(results, "aggregate/report.tsv").readLines())
        assertTrue(rows.any { it.startsWith(":#4\tReplaceLogical\t") && "\tKILLED\t" in it })
        assertEquals(listOf(":#0", ":#1", ":#2", ":#4"), rows.map { it.substringBefore('\t') })
        val eliminated = File(results, "catalog/scope.tsv").readLines().filter { it.startsWith("eliminated\t") }
        assertTrue(eliminated.any { "\t:#3\tConditionalBoundary;" in it })
        assertTrue(eliminated.any { "\t:#5\tNegateEquality;" in it })
        assertTrue("4 mutants, 0 survived, score 100%" in output, output)
        assertTrue("4 unique mutants, 0 unjudged, 0 unresolved, 0 skipped tasks, score 100%" in output, output)
    }

    @Test
    fun `a body after a guard that always ends in Nothing is excluded from the module and aggregate denominators`(@TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        // 첫 `if (x < y)`가 참이면 `fail()`이 끝나지 않아서, 같은 비교를 다시 하는 둘째 `if`의 본문에는 `x < y`로 닿을 수 없음.
        sample.source("src/main/kotlin/Guard.kt", """
            @Suppress("mutakt") fun fail(): Nothing = throw IllegalStateException("less")
            fun check(x: Int, y: Int): String {
                if (x < y) fail()
                if (x < y) return if (x == 7) "seven" else "other"
                return "off"
            }
        """)
        sample.source("src/test/kotlin/GuardTest.kt", """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Assertions.assertThrows
            import org.junit.jupiter.api.Test
            class GuardTest {
                @Test fun boundary() {
                    val values = listOf(Int.MIN_VALUE, -1, 0, 1, 7, Int.MAX_VALUE)
                    for (x in values) for (y in values) {
                        if (x < y) assertThrows(IllegalStateException::class.java) { check(x, y) } else assertEquals("off", check(x, y))
                    }
                }
            }
        """)
        val output = sample.gradle("mutateAggregate", "-Pmutakt=true").build().output
        val results = File(dir, "build/mutakt")

        // 목록에는 두 비교의 변이체 넷만 남고, 닿을 수 없는 본문의 `x == 7` 변이체는 범위 파일에 `eliminated`로만 남음.
        val catalog = File(results, "catalog/mutants.tsv").readLines().drop(1).map { it.split('\t') }
        assertEquals(listOf(":#0", ":#1", ":#2", ":#3"), catalog.map { it[0] })
        assertTrue(catalog.none { it[1] == "NegateEquality" }, catalog.toString())
        assertTrue(File(results, "catalog/scope.tsv").readLines().any {
            it.startsWith("eliminated\t") && "\t:#4\tNegateEquality;" in it
        })

        // 보고서와 메타데이터, 모듈 요약과 집계가 같은 분모 넷을 씀.
        val rows = File(results, "report.tsv").readLines()
        assertEquals(rows, File(results, "aggregate/report.tsv").readLines())
        assertEquals(listOf(":#0", ":#1", ":#2", ":#3"), rows.map { it.substringBefore('\t') })
        assertTrue(rows.all { "\tKILLED\t" in it }, rows.toString())
        val metadata = values(File(results, "run-metadata.tsv"))
        assertEquals("4", metadata["catalog_mutants"])
        assertEquals("KILLED=4", metadata["verdicts"])
        assertEquals("100%", metadata["score"])
        assertTrue("4 mutants, 0 survived, score 100%" in output, output)
        assertTrue("4 unique mutants, 0 unjudged, 0 unresolved, 0 skipped tasks, score 100%" in output, output)
    }

    @Test
    fun `a stable integer minus itself keeps only its arithmetic mutant in the catalog report and both scores`(@TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        // `x - x`는 늘 0이라 0을 돌려주는 반환 변이체는 어떤 테스트로도 잡을 수 없어 목록에 없고, `x + x`만 남음.
        sample.source("src/main/kotlin/Cancel.kt", "fun cancelled(x: Int): Int = x - x")
        sample.source("src/test/kotlin/CancelTest.kt", """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Test
            class CancelTest { @Test fun zero() = assertEquals(0, cancelled(1)) }
        """)
        val output = sample.gradle("mutateAggregate", "-Pmutakt=true").build().output
        val results = File(dir, "build/mutakt")

        val catalog = File(results, "catalog/mutants.tsv").readLines().drop(1).map { it.split('\t') }
        assertEquals(listOf(listOf(":#0", "ReplaceArithmetic")), catalog.map { it.take(2) })
        assertTrue(catalog.single()[2].endsWith("Cancel.kt"), catalog.toString())
        val rows = File(results, "report.tsv").readLines().map { it.split('\t') }
        assertEquals(File(results, "report.tsv").readLines(), File(results, "aggregate/report.tsv").readLines())
        assertEquals(listOf(":#0", "ReplaceArithmetic", catalog.single()[2], catalog.single()[3], "KILLED"), rows.single().take(5))
        val metadata = values(File(results, "run-metadata.tsv"))
        assertEquals("1", metadata["catalog_mutants"])
        assertEquals("KILLED=1", metadata["verdicts"])
        assertEquals("100%", metadata["score"])
        assertTrue("1 mutant, 0 survived, score 100%" in output, output)
        assertTrue("1 unique mutants, 0 unjudged, 0 unresolved, 0 skipped tasks, score 100%" in output, output)
    }

    @Test
    fun `a single headerless row cannot take the no-mutations path`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/One.kt", "fun one(n: Int) = n >= 1")
        File(dir, "chosen.tsv").writeText(":#0\tOp\tOne.kt\t1\t1\n")
        File(dir, "build.gradle.kts").appendText("""

            tasks.named<dev.mutakt.gradle.MutateTask>("mutate") {
                catalog.set(layout.projectDirectory.file("chosen.tsv"))
            }
        """)
        val failed = sample.gradle("mutate", "-Pmutakt=true").buildAndFail()
        assertTrue("invalid catalog" in failed.output && "invalid header" in failed.output, failed.output)
        assertFalse(File(dir, "build/mutakt/report.tsv").exists())
    }

    @Test
    fun `a large test suite records its full size and only the first twenty names`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText("\ntasks.test { enabled = false }\n")
        sample.source("src/main/kotlin/Feature.kt", "fun feature() = true")
        val classes = (1..21).map { "Check" + it.toString().padStart(2, '0') }
        sample.source("src/test/kotlin/Checks.kt", classes.joinToString("\n") { "class $it" })

        sample.gradle("mutate", "-Pmutakt=true").build()
        val metadata = File(dir, "build/mutakt/run-metadata.tsv")
        val entries = values(metadata)
        assertEquals("21", entries["test_class_count"])
        assertEquals(classes.take(20).joinToString(",") + ",...", entries["test_classes"])
    }

    @Test
    fun `mutate writes exact bounded run metadata without environment or command line`(@TempDir dir: File) {
        val sample = ageProject(dir)
        File(dir, "build.gradle.kts").appendText("\n" + """
            mutakt {
                snapshotMaxFiles.set(123456L)
                ignoredEnvironmentVariables.add("PRIVATE_PATTERN_*")
            }
        """.trimIndent())
        sample.source("src/main/kotlin/Hidden.kt", "@file:Suppress(\"mutakt\")\nfun hidden(n: Int) = n > 1")
        sample.source("src/main/kotlin/Helper.kt", "@Suppress(\"mutakt\") fun skipped(n: Int) = n < 1")
        val built = sample.gradle("mutate", "-Pmutakt=true").withEnvironment(System.getenv() + ("MUTAKT_SECRET_PROBE" to "s3cr3t-value")).build()
        val metadataFile = File(dir, "build/mutakt/run-metadata.tsv")
        val text = metadataFile.readText()
        val values = values(metadataFile)
        assertEquals("junit", values["execution_mode"])
        assertEquals("junit", values["requested_execution_mode"])
        assertEquals("1073741824", values["snapshot_max_bytes"])
        assertEquals("123456", values["snapshot_max_files"])
        assertEquals("1", values["ignored_environment_pattern_count"])
        assertEquals("0", values["configured_test_fork_every"])
        assertEquals("1", values["configured_test_max_parallel_forks"])
        assertEquals("none", values["configured_test_timeout_millis"])
        assertEquals(RELAXED_TIMEOUT_FLOOR_MILLIS.toString(), values["timeout_floor_override_millis"])
        assertFalse("PRIVATE_PATTERN" in text)
        assertEquals("completed", values["status"])
        assertEquals("relative-1", values["timeout_rule"])
        assertEquals("2", values["failure_repeats"])
        assertEquals("1", values["test_class_count"])
        assertEquals("AgeTest", values["test_classes"])
        assertEquals("build/mutakt/report.tsv", values["report"])
        assertEquals("build/mutakt/catalog/mutants.tsv", values["catalog"])
        assertEquals("4", values["catalog_mutants"])
        assertEquals("4", values["report_rows"])
        assertEquals("0", values["unjudged_mutants"])
        // adult(30) kills the mutants that flip the result or return false, and misses the boundary move and `true`.
        val reported = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] }.sorted()
        assertEquals(listOf("KILLED", "KILLED", "SURVIVED", "SURVIVED"), reported)
        assertEquals("KILLED=2,SURVIVED=2", values["verdicts"])
        assertEquals("50%", values["score"])
        assertEquals("build", values["excluded_roots"])
        assertTrue(values.getValue("operators_in_catalog").let { ops -> ops.split(",").sumOf { it.substringAfter("=").toInt() } == 4 }, values.toString())
        assertTrue(values.getValue("source_coverage").startsWith("unknown"), values.toString())
        assertEquals("verified", values["compiler_scope"])
        assertEquals("11", values["active_operators"])
        assertEquals("2", values["source_files_included"])
        assertEquals("1", values["source_files_suppressed"])
        assertEquals("1", values["suppressed_declarations"])
        assertEquals("size_limit=0,bytecode_fallback=0", values["compiler_skipped_code"])
        assertEquals("none", values["variant"])
        assertEquals("none", values["target_project"])
        assertEquals("build/mutakt/catalog/scope.tsv", values["scope_file"])
        assertTrue("mutakt: scope: task :mutate, source project :, variant none" in built.output, built.output)
        assertTrue("mutakt: scope: catalog coverage only; source coverage" in built.output, built.output)
        assertTrue("excluded (intentional) build" in built.output, built.output)
        assertTrue("11 active operators" in built.output && "suppressed=1" in built.output, built.output)
        val environment = "mutakt: environment: test Java ${values.getValue("test_java_version")}, host OS ${values.getValue("os_name")}, " +
            "execution junit, native encoding ${values.getValue("native_encoding")}, log charset setting auto"
        assertTrue(environment in built.output, built.output)
        assertFalse("s3cr3t-value" in built.output || "MUTAKT_SECRET_PROBE" in built.output)
        assertFalse("s3cr3t-value" in text || "MUTAKT_SECRET_PROBE" in text, "environment must not be recorded")
        assertFalse(dir.path in text, "absolute project paths must not be recorded")
        assertTrue(text.length < 4096, "metadata must stay small")
    }

    @Test
    fun `run metadata sharing a file with the report is rejected before anything is deleted`(@TempDir dir: File) {
        val sample = ageProject(dir)
        sample.gradle("mutate", "-Pmutakt=true").build()
        val report = File(dir, "build/mutakt/report.tsv")
        val catalog = File(dir, "build/mutakt/catalog/mutants.tsv")
        val reportBefore = report.readText()
        val catalogBefore = catalog.readText()
        File(dir, "build.gradle.kts").appendText(
            "\ntasks.named<dev.mutakt.gradle.MutateTask>(\"mutate\") { runMetadata.set(report) }\n",
        )
        val failed = sample.gradle("mutate", "-Pmutakt=true", "--rerun-tasks").buildAndFail()
        assertTrue("must use different files" in failed.output, failed.output)
        assertEquals(reportBefore, report.readText())
        assertEquals(catalogBefore, catalog.readText())
    }

    @Test
    fun `a mismatched scope invalidates the metadata but preserves the judged report`(@TempDir dir: File) {
        val sample = ageProject(dir)
        val args = arrayOf("mutate", "-Pmutakt=true", "--configuration-cache")
        sample.gradle(*args).build()
        val output = File(dir, "build/mutakt")
        val report = File(output, "report.tsv").readText()
        val chosen = File(dir, "chosen")
        File(output, "catalog").copyRecursively(chosen)
        File(dir, "build.gradle.kts").appendText("\ntasks.named<dev.mutakt.gradle.MutateTask>(\"mutate\") { catalog.set(layout.projectDirectory.file(\"chosen/mutants.tsv\")) }\n")
        sample.gradle(*args).build()
        val metadata = File(output, "run-metadata.tsv")
        assertEquals("verified", values(metadata)["compiler_scope"])
        val (input, manifest) = scopeFiles(File(chosen, "mutants.tsv"))
        val originalScope = input.readBytes()
        val originalManifest = manifest.readBytes()
        input.writeBytes(originalManifest)
        manifest.writeBytes(originalScope)
        sample.gradle(*args).build()
        assertTrue("invalid scope.tsv header" in values(metadata).getValue("compiler_scope"))
        input.writeBytes(originalScope)
        manifest.writeBytes(originalManifest)
        input.appendText("source\tDifferent.kt\t-\t-\tsuppressed\n")
        val stale = sample.gradle(*args).build()
        assertTrue("scope.sha256 does not match" in stale.output, stale.output)
        assertEquals("50%", values(metadata)["score"])
        assertEquals(report, File(output, "report.tsv").readText())
        val before = input.readText()
        File(dir, "build.gradle.kts").appendText("\ntasks.named<dev.mutakt.gradle.MutateTask>(\"mutate\") { runMetadata.set(layout.projectDirectory.file(\"chosen/scope.tsv\")) }\n")
        assertTrue("must use different files" in sample.gradle(*args).buildAndFail().output)
        assertEquals(before, input.readText())
    }

    @Test
    fun `target project metadata names the excluded roots of the selected source not the consumer`(@TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        sample.module("core")
        sample.module("app", ":core")
        File(dir, "core/build.gradle.kts").appendText("\nlayout.buildDirectory.set(layout.projectDirectory.dir(\"out\"))\n")
        sample.source("core/src/main/kotlin/Age.kt", "fun adult(age: Int) = age >= 18")
        sample.source("app/src/test/kotlin/AgeTest.kt", """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.Assertions.assertTrue
            class AgeTest { @Test fun adult() = assertTrue(adult(30)) }
        """)
        File(dir, "app/build.gradle.kts").appendText("\nmutakt { targetProject.set(\":core\"); testExecution.set(\"junit\") }\n")
        val result = sample.gradle(":app:mutate", "-Pmutakt=true").build()
        val values = values(File(dir, "app/build/mutakt/run-metadata.tsv"))
        assertEquals(":core", values["target_project"])
        assertEquals("verified", values["compiler_scope"])
        assertEquals("out/mutakt/catalog/scope.tsv", values["scope_file"])
        assertTrue("mutakt: scope: task :app:mutate, source project :core, variant none" in result.output, result.output)
        assertTrue("source details in out/mutakt/catalog/scope.tsv" in result.output, result.output)
        // Relative to the source project, whose build directory is the one the compiler excluded, not app/build.
        assertEquals("out", values["excluded_roots"])
    }

    @Test
    fun `a module with no mutation points records why nothing was judged`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Plain.kt", "fun plain() = \"plain\"")
        File(dir, "build.gradle.kts").appendText("\nmutakt { snapshotMaxFiles.set(providers.gradleProperty(\"limit\").map { it.toLong() }.orElse(100L)) }\n")
        val result = sample.gradle("mutate", "-Pmutakt=true").build()
        val metadata = File(dir, "build/mutakt/run-metadata.tsv")
        val first = values(metadata)
        assertEquals("not_judged", first["status"])
        assertTrue("mutakt: scope: task :mutate, source project :, variant none" in result.output, result.output)
        assertEquals("unavailable", first["score"])
        assertTrue("not 100% coverage" in first.getValue("score_unavailable_reason"), first.toString())
        assertTrue("mutakt: environment: test Java ${first.getValue("test_java_version")}" in result.output, result.output)
        assertEquals("100", first["snapshot_max_files"])
        sample.gradle("mutate", "-Pmutakt=true", "-Plimit=200").build()
        assertEquals("200", values(metadata)["snapshot_max_files"])
    }
}
