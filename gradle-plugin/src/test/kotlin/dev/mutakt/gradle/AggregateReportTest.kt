package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class AggregateReportTest {
    @Test
    fun `shared source mutants are counted once and skipped previous reports cannot inflate score`(@TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        sample.module("core")
        sample.source("core/src/main/kotlin/Age.kt", "fun adult(age: Int) = age >= 18")
        for ((module, age) in listOf("a" to 30, "b" to 18)) {
            sample.module(module, ":core")
            File(dir, "$module/build.gradle.kts").appendText("""

                mutakt { targetProject.set(":core"); testExecution.set("junit") }
                if (project.name == "a") {
                    tasks.named<dev.mutakt.gradle.MutateTask>("mutate") {
                        report.set(layout.buildDirectory.file("custom/report.tsv"))
                    }
                }
                if (providers.gradleProperty("skipB").isPresent && project.name == "b") {
                    tasks.named("mutate") { onlyIf { false } }
                }
            """)
            sample.source("$module/src/test/kotlin/${module.uppercase()}Test.kt", """
                import org.junit.jupiter.api.Test
                import org.junit.jupiter.api.Assertions.assertTrue
                class ${module.uppercase()}Test { @Test fun checkAge() { assertTrue(adult($age)); assertTrue(!adult(10)) } }
            """)
        }
        val report = File(dir, "build/mutakt/aggregate/report.tsv")
        val first = sample.gradle("mutateAggregate", "-Pmutakt=true", "--configuration-cache").build()
        assertTrue("aggregate 4 unique mutants, 0 unjudged, 0 unresolved, 0 skipped tasks, score 100%" in first.output, first.output)
        val rows = report.readLines()
        assertEquals(4, rows.size)
        assertTrue(File(dir, "a/build/custom/report.tsv").isFile)
        assertFalse(File(dir, "a/build/mutakt/report.tsv").exists())
        assertTrue(rows.all { it.split('\t')[4] == "KILLED" }, rows.toString())
        val reused = sample.gradle("mutateAggregate", "-Pmutakt=true", "--configuration-cache").build()
        assertTrue("Configuration cache entry reused" in reused.output, reused.output)
        assertEquals(rows, report.readLines())
        assertTrue("0 skipped tasks, score 100%" in reused.output, reused.output)
        val skipped = sample.gradle("mutateAggregate", "-Pmutakt=true", "-PskipB", "--configuration-cache").build()
        assertTrue("1 skipped tasks, score unavailable" in skipped.output, skipped.output)
        assertEquals(listOf("KILLED", "SURVIVED", "KILLED", "KILLED"), report.readLines().map { it.split('\t')[4] })
        val tasks = File(dir, "build/mutakt/aggregate/tasks.tsv").readLines()
        assertEquals("task\tcurrent\treport\tcatalog\treason\tmetadata", tasks.first())
        assertTrue(tasks.drop(1).all { it.split('\t').last().endsWith("run-metadata.tsv") }, tasks.toString())
        assertTrue("previous report excluded" in tasks.joinToString("\n"))
    }

    @Test
    fun `unjudged catalog entries prevent a misleading aggregate percentage`(@TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        sample.source("src/main/kotlin/Age.kt", "fun adult(age: Int) = age >= 18")
        val result = sample.gradle("mutateAggregate", "-Pmutakt=true").build()
        assertTrue("aggregate 0 unique mutants, 4 unjudged, 0 unresolved, 0 skipped tasks, score unavailable" in result.output, result.output)
        assertEquals("", File(dir, "build/mutakt/aggregate/report.tsv").readText())
    }
}
