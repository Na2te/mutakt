package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class RunMetadataTest {
    private fun row(id: String, verdict: String) = listOf(id, "Op", "/src/A.kt", "1", verdict, "1")

    private fun relation(catalog: List<String>, rows: List<List<String>>, reason: String? = null) =
        reportRelationship(catalog, rows, reason).toMap()

    @Test
    fun `no mutants is not full coverage and has no score`() {
        val relation = relation(emptyList(), emptyList())
        assertEquals("unavailable", relation["score"])
        assertTrue("not 100% coverage" in relation.getValue("score_unavailable_reason"))
    }

    @Test
    fun `not judged reason explains the missing score`() {
        val relation = relation(listOf("a", "b", "c"), emptyList(), "no test classes found")
        assertEquals("unavailable", relation["score"])
        assertEquals("not judged: no test classes found", relation["score_unavailable_reason"])
        assertEquals("3", relation["unjudged_mutants"])
    }

    @Test
    fun `unresolved results and unjudged catalog mutants withhold the score`() {
        val unresolved = relation(listOf("a", "b"), listOf(row("a", "KILLED"), row("b", "CRASHED")))
        assertEquals("unavailable", unresolved["score"])
        assertEquals("1 unresolved results", unresolved["score_unavailable_reason"])
        assertEquals("CRASHED=1,KILLED=1", unresolved["verdicts"])
        val missing = relation(listOf("a", "b", "c"), listOf(row("a", "KILLED"), row("b", "SURVIVED")))
        assertEquals("unavailable", missing["score"])
        assertEquals("1 catalog mutants have no report row", missing["score_unavailable_reason"])
    }

    @Test
    fun `a report that does not match the catalog identities never gets a percentage`() {
        val unknownVerdict = relation(listOf("a"), listOf(row("a", "MAYBE")))
        assertEquals("unavailable", unknownVerdict["score"])
        assertTrue("unknown verdict" in unknownVerdict.getValue("score_unavailable_reason"))
        val malformed = relation(listOf("a"), listOf(listOf("a", "Op")))
        assertEquals("unavailable", malformed["score"])
        // Same row count as the catalog, but the IDs differ: a count comparison would call this complete.
        val otherId = relation(listOf("a", "b"), listOf(row("a", "KILLED"), row("x", "KILLED")))
        assertEquals("unavailable", otherId["score"])
        assertEquals("1", otherId["unlisted_report_rows"])
        val duplicate = relation(listOf("a", "b"), listOf(row("a", "KILLED"), row("a", "KILLED")))
        assertEquals("unavailable", duplicate["score"])
        assertEquals("1 duplicate report rows", duplicate["score_unavailable_reason"])
        val extra = relation(listOf("a"), listOf(row("a", "KILLED"), row("b", "KILLED")))
        assertEquals("unavailable", extra["score"])
    }

    @Test
    fun `a complete report scores caught mutants rounded down`() {
        val relation = relation(listOf("a", "b", "c"), listOf(row("a", "KILLED"), row("b", "TIMED_OUT"), row("c", "SURVIVED")))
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
        val lines = scopeSummaryLines(mapOf("operators_in_catalog" to "A=2"))
        assertTrue("operators with mutants A=2" in lines[0] && "excluded (intentional) unknown" in lines[0], lines.toString())
        assertTrue("catalog coverage only" in lines[1])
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
    fun `mutate writes exact bounded run metadata without environment or command line`(@TempDir dir: File) {
        val sample = ageProject(dir)
        val built = sample.gradle("mutate", "-Pmutakt=true").withEnvironment(System.getenv() + ("MUTAKT_SECRET_PROBE" to "s3cr3t-value")).build()
        val metadataFile = File(dir, "build/mutakt/run-metadata.tsv")
        val text = metadataFile.readText()
        val values = values(metadataFile)
        assertEquals("junit", values["execution_mode"])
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
        assertTrue(values.getValue("suppressed_declarations").startsWith("unknown"))
        assertTrue(values.getValue("compiler_skipped_code").startsWith("unknown"))
        assertEquals("none", values["variant"])
        assertEquals("none", values["target_project"])
        assertTrue("mutakt: scope: catalog coverage only; source coverage" in built.output, built.output)
        assertTrue("excluded (intentional) build" in built.output, built.output)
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
        sample.gradle(":app:mutate", "-Pmutakt=true").build()
        val values = values(File(dir, "app/build/mutakt/run-metadata.tsv"))
        assertEquals(":core", values["target_project"])
        // Relative to the source project, whose build directory is the one the compiler excluded, not app/build.
        assertEquals("out", values["excluded_roots"])
    }

    @Test
    fun `a module with no mutation points records why nothing was judged`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Plain.kt", "fun plain() = \"plain\"")
        sample.gradle("mutate", "-Pmutakt=true").build()
        val values = values(File(dir, "build/mutakt/run-metadata.tsv"))
        assertEquals("not_judged", values["status"])
        assertEquals("unavailable", values["score"])
        assertTrue("not 100% coverage" in values.getValue("score_unavailable_reason"), values.toString())
    }
}
