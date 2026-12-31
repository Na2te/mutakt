package dev.mutakt.gradle

import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File

class NestedInvocationTest {
    @Test
    fun `offline and abbreviated exclusions reach the baseline mutants and verification`(@TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        File(dir, "build.gradle.kts").appendText("\n" + """

            val prepare = tasks.register("probePrepare") { doLast { error("excluded task ran") } }
            val offline = gradle.startParameter.isOffline
            val workers = gradle.startParameter.maxWorkerCount
            val observations = file("offline.txt")
            tasks.test {
                dependsOn(prepare)
                doFirst { observations.appendText(offline.toString() + "," + workers + "\n") }
            }
        """.trimIndent())
        sample.source("src/main/kotlin/A.kt", "fun number(n: Int): Int = n")
        sample.source("src/test/kotlin/ATest.kt", """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Test
            class ATest { @Test fun numberIsPreserved() { assertEquals(2, number(2)) } }
        """)
        sample.gradle("testClasses", "-Pmutakt=true").build()
        val args = arrayOf("build", "mutate", "-Pmutakt=true", "--offline", "-x", "pP", "-x", "test", "--configuration-cache")
        fun run(workers: Int) = sample.gradle(*args, "--max-workers=$workers").build()
        val firstRun = run(1)
        assertTrue("the outer build excludes :test" in firstRun.output, firstRun.output)
        assertEquals("KILLED", File(dir, "build/mutakt/report.tsv").readLines().single().split('\t')[4])
        val observations = File(dir, "offline.txt")
        val first = observations.readLines()
        assertTrue(first.size >= 5, first.toString())
        assertEquals(setOf("true,1"), first.toSet())
        assertEquals(TaskOutcome.UP_TO_DATE, run(1).task(":mutate")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, run(2).task(":mutate")?.outcome)
        assertEquals(setOf("true,2"), observations.readLines().drop(first.size).toSet())
    }

    @ParameterizedTest @ValueSource(strings = ["current", "8.3"])
    fun `exclusions preserve the default project and exempt only the backing test`(version: String, @TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        if (version == "8.3") {
            val jdk = System.getProperty("mutakt.jdk17")
            assumeTrue(jdk != null, "Gradle 8.3 needs JDK 17")
            sample.source("gradle.properties", "org.gradle.java.home=${jdk.replace('\\', '/')}")
        }
        sample.module("left")
        sample.module("right")
        File(dir, "build.gradle.kts").appendText("\n" + """

            allprojects { tasks.register("probePrepare") }
        """.trimIndent())
        File(dir, "left/build.gradle.kts").appendText("\n" + """

            mutakt { testExecution.set(providers.gradleProperty("mode").orElse("gradle")) }
            tasks.register("invocation") {
                val settings = tasks.named<dev.mutakt.gradle.MutateTask>("mutate").flatMap { it.gradleTestSettings }
                doLast {
                    val values = settings.get()
                    println("working=" + file(values.getValue("projectDir")).name)
                    println("excluded=" + values.filterKeys { it.startsWith("excludedTask.") }.values.sorted())
                    println("offline=" + values["offline"])
                }
            }
        """.trimIndent())
        fun observe(vararg args: String) = sample.gradle(":left:invocation", *args)
            .apply { if (version != "current") withGradleVersion(version) }.build().output
        val root = observe("-x", "test", "-x", "pP")
        assertTrue(":right:test" in root && ":left:test," !in root, root)
        assertTrue("working=${dir.name}" in root && "pP" in root, root)
        val sub = observe("-p", "left", "-x", "test", "-x", "pP")
        assertTrue("working=left" in sub && ":right:test" !in sub, sub)
        val absolute = observe("-p", "left", "-x", ":right:probePrepare", "--offline")
        assertTrue("working=${dir.name}" in absolute && ":right:probePrepare" in absolute && "offline=true" in absolute, absolute)
        assertTrue("offline=true" in observe("--offline"))
        assertTrue("right:pP" in observe("-x", "right:pP"))
        assertTrue("working=${dir.name}" in observe("-p", "left"))
        val direct = observe("-Pmode=junit", "--offline", "-x", ":right:probePrepare")
        assertTrue("offline=null" in direct && ":right:probePrepare" !in direct, direct)
        if (version == "current") {
            fun checkOutcome(expected: TaskOutcome, vararg args: String) {
                val run = sample.gradle(":left:mutate", "-Pmutakt=true", "--info", *args).build()
                assertEquals(expected, run.task(":left:mutate")?.outcome, run.output.substringAfterLast("> Task :left:mutate\n"))
            }
            checkOutcome(TaskOutcome.SUCCESS)
            checkOutcome(TaskOutcome.UP_TO_DATE, "-p", "left")
            checkOutcome(TaskOutcome.SUCCESS, "-x", "pP")
            checkOutcome(TaskOutcome.SUCCESS, "-p", "left", "-x", "pP")
        }
    }

    @Test
    fun `a late invalid exclusion identifies the selector and backing test`(@TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        File(dir, "build.gradle.kts").appendText("\n" + """
            mutakt { testExecution.set("gradle") }
            tasks.register("showExclusions") {
                val settings = tasks.named<dev.mutakt.gradle.MutateTask>("mutate").flatMap { it.gradleTestSettings }
                val start = gradle.startParameter
                doLast {
                    // An outer plugin adds a selector after Gradle validated the task graph.
                    start.setExcludedTaskNames(setOf(":missingProject:prepare"))
                    settings.get()
                }
            }
        """.trimIndent())
        val output = sample.gradle("showExclusions").buildAndFail().output
        assertTrue("mutakt: cannot resolve excluded task ':missingProject:prepare' for :test" in output, output)
        assertTrue("use an absolute task path including its build and project names" in output, output)
    }

    @Test
    fun `an included build receives its own local exclusions`(@TempDir dir: File) {
        File(dir, "settings.gradle.kts").writeText("rootProject.name = \"outside\"\nincludeBuild(\"included\")")
        File(dir, "build.gradle.kts").writeText("tasks.register(\"outerPrepare\")")
        val included = File(dir, "included").apply { mkdir() }
        val sample = SampleProject(included, published = true)
        File(included, "settings.gradle.kts").appendText("\ninclude(\"childTools\")\n")
        val child = File(included, "childTools").apply { mkdir() }
        File(child, "build.gradle.kts").writeText("tasks.register(\"childPrepare\")")
        File(included, "build.gradle.kts").appendText("\n" + """
            tasks.register("probePrepare")
            mutakt { testExecution.set("gradle") }
            tasks.register("showExclusions") {
                val settings = tasks.named<dev.mutakt.gradle.MutateTask>("mutate").flatMap { it.gradleTestSettings }
                doLast { println("local exclusions " + settings.get().filterKeys { it.startsWith("excludedTask.") }.values) }
            }
        """.trimIndent())
        val output = sample.gradle(":included:showExclusions", "-x", ":included:pP", "-x", ":outerPrepare",
            "-x", ":included:cT:cP", "-x", ":included:test").withProjectDir(dir).build().output
        val local = output.lineSequence().single { it.startsWith("local exclusions ") }
        val paths = local.substringAfter('[').substringBeforeLast(']').split(", ")
        assertTrue(":probePrepare" in paths && ":childTools:childPrepare" in paths, local)
        assertTrue(":test" !in paths && "included:" !in local && "outerPrepare" !in local, local)
        assertTrue("the outer build excludes :test" in output, output)
    }
}
