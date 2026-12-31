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

    @Test
    fun `a partial current report withholds the score and a missing report withdraws the previous aggregate`(@TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        sample.source("src/main/kotlin/Numbers.kt", "fun first() = 7\nfun second() = 9")
        sample.source("src/test/kotlin/NumbersTest.kt", """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.Assertions.*
            class NumbersTest {
                @Test fun values() { assertEquals(7, first()); assertTrue(second() >= 0) }
            }
        """)
        File(dir, "build.gradle.kts").appendText("\n" + """
            val damage = providers.gradleProperty("damagedInput")
            val moduleReport = layout.buildDirectory.file("mutakt/report.tsv")
            tasks.named("mutateAggregate") {
                doFirst {
                    val file = moduleReport.get().asFile
                    when (damage.orNull) {
                        "timeout" -> file.writeText(file.readText().replace("\tSURVIVED\t", "\tTIMED_OUT\t"))
                        "unresolved" -> file.writeText(file.readText()
                            .replace("\tKILLED\t", "\tCRASHED\t").replace("\tSURVIVED\t", "\tUNSTABLE\t"))
                        "partial" -> file.writeText(file.readLines().single { it.split('\t')[4] == "KILLED" } + "\n")
                        "missing" -> check(file.delete())
                        else -> Unit
                    }
                }
            }
        """.trimIndent())
        fun run(vararg options: String) = sample.gradle("mutateAggregate", "-Pmutakt=true", "--no-build-cache", *options)
        val module = File(dir, "build/mutakt/report.tsv")
        val aggregate = File(dir, "build/mutakt/aggregate/report.tsv")
        val tasks = aggregate.resolveSibling("tasks.tsv")
        val complete = run().build()
        assertTrue("aggregate 2 unique mutants, 0 unjudged, 0 unresolved, 0 skipped tasks, score 50%" in complete.output, complete.output)
        val completeReport = module.readBytes()
        val rows = aggregate.readLines()
        assertEquals(setOf("KILLED", "SURVIVED"), rows.map { it.split('\t')[4] }.toSet())

        val timeout = run("-PdamagedInput=timeout").build()
        assertTrue("aggregate 2 unique mutants, 0 unjudged, 0 unresolved, 0 skipped tasks, score 100%" in timeout.output, timeout.output)
        assertEquals(setOf("KILLED", "TIMED_OUT"), aggregate.readLines().map { it.split('\t')[4] }.toSet())

        module.writeBytes(completeReport)
        val unresolved = run("-PdamagedInput=unresolved").build()
        assertTrue("aggregate 2 unique mutants, 0 unjudged, 2 unresolved, 0 skipped tasks, score unavailable" in unresolved.output, unresolved.output)
        assertEquals(setOf("CRASHED", "UNSTABLE"), aggregate.readLines().map { it.split('\t')[4] }.toSet())

        module.writeBytes(completeReport)
        val partial = run("-PdamagedInput=partial").build()
        assertTrue("aggregate 1 unique mutants, 1 unjudged, 0 unresolved, 0 skipped tasks, score unavailable" in partial.output, partial.output)
        assertEquals(rows.filter { it.split('\t')[4] == "KILLED" }, aggregate.readLines())
        assertTrue(tasks.readLines().drop(1).single().startsWith(":mutate\ttrue\t"))

        module.writeBytes(completeReport)
        val missing = run("-PdamagedInput=missing").buildAndFail()
        assertTrue("current report is missing for :mutate" in missing.output, missing.output)
        assertFalse(aggregate.exists())
        assertFalse(tasks.exists())
    }

    @Test
    fun `an unjudged suite cannot reuse the id of a different source point to publish a score`(@TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        sample.module("uncovered")
        sample.source("src/main/kotlin/Checked.kt", "fun checked() = 7")
        sample.source("src/test/kotlin/CheckedTest.kt", """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.Assertions.assertEquals
            class CheckedTest { @Test fun value() = assertEquals(7, checked()) }
        """)
        sample.source("uncovered/src/main/kotlin/Uncovered.kt", "fun uncovered() = 9")
        File(dir, "build.gradle.kts").appendText("\n" + """
            if (providers.gradleProperty("staleCatalogId").isPresent) {
                tasks.named<dev.mutakt.gradle.MutateAggregateTask>("mutateAggregate") {
                    val paths = catalogPaths
                    doFirst {
                        val judged = File(paths.get().getValue(":mutate")).readLines().last().split('\t')
                        val stale = File(paths.get().getValue(":uncovered:mutate"))
                        val (header, source) = stale.readLines()
                        val fields = source.split('\t').toMutableList()
                        check(fields[0] != judged[0] && fields[2] != judged[2])
                        fields[0] = judged[0]
                        stale.writeText(header + "\n" + fields.joinToString("\t") + "\n")
                    }
                }
            }
        """.trimIndent())
        fun run(vararg options: String) = sample.gradle("mutateAggregate", "-Pmutakt=true", "--no-build-cache", *options)
        val aggregate = File(dir, "build/mutakt/aggregate/report.tsv")
        val module = File(dir, "build/mutakt/report.tsv")
        val uncovered = File(dir, "uncovered/build/mutakt/report.tsv")
        val clean = run().build()
        assertTrue("aggregate 1 unique mutants, 1 unjudged, 0 unresolved, 0 skipped tasks, score unavailable" in clean.output, clean.output)
        val judged = aggregate.readLines().single().split('\t')
        assertEquals("KILLED", judged[4])
        assertEquals("", uncovered.readText())
        val original = module.readBytes()

        val conflict = run("-PstaleCatalogId=true").buildAndFail()
        assertTrue("catalog identity conflict for mutant ${judged[0]}" in conflict.output, conflict.output)
        assertTrue("(task :uncovered:mutate)" in conflict.output, conflict.output)
        assertFalse(aggregate.exists())
        assertFalse(aggregate.resolveSibling("tasks.tsv").exists())
        assertArrayEquals(original, module.readBytes())
        assertEquals("", uncovered.readText())
    }
}
