package dev.mutakt.gradle

import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File

/** 소스·테스트·JUnit이 없는 모듈이 평소 빌드와 다른 모듈의 `mutate`를 막지 않는지 봄. 멀티모듈에 플러그인을 일괄 적용하면 흔히 생기는 모듈임. */
class ModuleWithoutTestsTest {
    private val withoutJUnit = "plugins {\n    kotlin(\"jvm\")\n    id(\"io.github.na2te.mutakt\")\n}\n"

    /** JUnit이 있는 `:app`이 `:core`에 의존하는 프로젝트. `:core`에는 테스트가 없고, 빌드 스크립트는 [coreScript]로 바꿈. */
    private fun multiModule(dir: File, coreScript: (String) -> String = { withoutJUnit }): SampleProject {
        val sample = SampleProject(dir)
        sample.module("core")
        File(dir, "core/build.gradle.kts").let { it.writeText(coreScript(it.readText())) }
        sample.source("core/src/main/kotlin/Core.kt", "fun positive(x: Int) = x > 0")
        sample.module("app", "core")
        sample.source("app/src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "app/src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class AgeTest {
                @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )
        return sample
    }

    @Test
    fun `a regular build works when a dependency module has no JUnit`(@TempDir dir: File) {
        val result = multiModule(dir).gradle(":app:compileKotlin").build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":app:compileKotlin")?.outcome)
    }

    @Test
    fun `a regular build does not resolve the test dependencies of a dependency module`(@TempDir dir: File) {
        val sample = multiModule(dir) { script ->
            script + "\nconfigurations.named(\"testRuntimeClasspath\") { incoming.beforeResolve { println(\"resolved core tests\") } }\n"
        }

        val output = sample.gradle(":app:compileKotlin").build().output

        assertFalse("resolved core tests" in output, output)
    }

    @Test
    fun `an empty module without JUnit finishes normally`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").writeText(withoutJUnit)

        val output = sample.gradle("mutate", "-Pmutakt=true").build().output

        assertTrue("no mutation points found" in output, output)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `sources without tests are reported as not judged`(hasJUnit: Boolean, @TempDir dir: File) {
        val sample = SampleProject(dir)
        if (!hasJUnit) File(dir, "build.gradle.kts").writeText(withoutJUnit)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")

        fun mutate() = sample.gradle("mutate", "-Pmutakt=true", "--info").build()
        val output = mutate().output
        val scripts = File(dir, "config/optional").apply { mkdirs() }
        File(dir, ".kotlin/errors").mkdirs()
        val same = mutate()

        assertTrue("no test classes" in output && "4 mutants" in output, output)
        assertEquals(emptyList<String>(), File(dir, "build/mutakt/report.tsv").readLines())
        // 바뀐 것이 없어 UP-TO-DATE여도 판정하지 못한 까닭을 다시 알림.
        assertEquals(TaskOutcome.UP_TO_DATE, same.task(":mutate")?.outcome, same.output)
        assertTrue("no test classes found, so 4 mutants are not judged" in same.output, same.output)
        File(scripts, "defaults.gradle").writeText("// settings for test tasks")
        val changed = mutate()
        assertEquals(TaskOutcome.SUCCESS, changed.task(":mutate")?.outcome, changed.output)
    }

    @Test
    fun `a module without tests does not stop the other modules`(@TempDir dir: File) {
        val result = multiModule(dir).gradle("mutate", "-Pmutakt=true").build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":core:mutate")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":app:mutate")?.outcome)
        assertEquals(4, File(dir, "app/build/mutakt/report.tsv").readLines().size)
    }

    @ParameterizedTest
    @ValueSource(strings = ["junit", "gradle"])
    fun `test helpers without tests leave dependency mutants to the consumer`(execution: String, @TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        sample.module("core")
        sample.module("checks", "core")
        sample.source("core/src/main/kotlin/Feature.kt", "fun feature() = true")
        sample.source("core/src/test/kotlin/TestInputs.kt", "class TestInputs")
        sample.source("checks/src/test/kotlin/FeatureTest.kt", """
            import org.junit.jupiter.api.Test
            class FeatureTest { @Test fun enabled() { check(feature()) } }
        """)
        File(dir, "core/build.gradle.kts").appendText("\n" + """
            dependencies { testRuntimeOnly("org.junit.platform:junit-platform-launcher") }
            if (!providers.gradleProperty("strict").isPresent) tasks.test { failOnNoDiscoveredTests.set(false) }
            mutakt { testExecution.set("$execution") }
        """.trimIndent())
        File(dir, "checks/build.gradle.kts").appendText("\n" + """
            mutakt { targetProject.set(":core"); testExecution.set("junit") }
        """.trimIndent())

        sample.gradle(":core:test").build()
        val aggregate = sample.gradle("mutateAggregate", "-Pmutakt=true", "--configuration-cache").build()
        val skippedReason = File(dir, "core/build/mutakt/not-judged.txt").readText()
        assertTrue("no test classes with runnable tests" in skippedReason, skippedReason)
        assertEquals("", File(dir, "core/build/mutakt/report.tsv").readText())
        assertEquals("KILLED", File(dir, "build/mutakt/aggregate/report.tsv").readLines().single().split('\t')[4])
        assertTrue("0 unjudged, 0 unresolved, 0 skipped tasks, score 100%" in aggregate.output, aggregate.output)

        val strict = sample.gradle(":core:mutate", "-Pmutakt=true", "-Pstrict", "--configuration-cache").buildAndFail()
        assertEquals(TaskOutcome.FAILED, strict.task(":core:mutate")?.outcome, strict.output)
        assertTrue("no tests were discovered" in strict.output || "did not discover any tests" in strict.output, strict.output)

        sample.source("core/src/test/kotlin/EmptyFactory.kt", """
            import org.junit.jupiter.api.DynamicTest
            import org.junit.jupiter.api.TestFactory
            class EmptyFactory { @TestFactory fun cases() = emptyList<DynamicTest>() }
        """)
        val factory = sample.gradle(":core:mutate", "-Pmutakt=true").buildAndFail()
        assertTrue("no test passed" in factory.output, factory.output)
    }

    @Test
    fun `forcing direct JUnit without Vintage stops the task with an engine hint`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").writeText(
            withoutJUnit + "dependencies { testImplementation(\"junit:junit:4.13.2\") }\nmutakt { testExecution.set(\"junit\") }\n",
        )
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.Assert.assertTrue
            import org.junit.Test

            class AgeTest {
                @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )

        val result = sample.gradle("mutate", "-Pmutakt=true").buildAndFail()

        assertEquals(TaskOutcome.FAILED, result.task(":mutate")?.outcome)
        assertTrue("verified 'junit-vintage' JUnit Platform engine" in result.output, result.output)
        // JUnit 4 테스트는 vintage 엔진만 더하면 돌아 그 방법을 알려 줌.
        assertTrue("junit-vintage-engine" in result.output, result.output)
    }
}
