package dev.mutakt.gradle

import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File

/** 테스트 JVM이 `test` 태스크와 같은 환경에서 도는지 봄. 환경이 다르면 평소와 다른 결과로 판정하게 됨. */
class TestTaskSettingsTest {
    private val assertTests =
        """
        import org.junit.jupiter.api.Test

        class AgeTest {
            @Test fun edge() { assert(isAdult(18)); assert(!isAdult(17)) }
        }
        """

    @Test
    fun `assert statements check the code as they do under the test task`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("src/test/kotlin/AgeTest.kt", assertTests)

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "KILLED"), statuses(dir))
    }

    @Test
    fun `assertions stay off when the test task turns them off`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText("\ntasks.test { enableAssertions = false }\n")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("src/test/kotlin/AgeTest.kt", assertTests)

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("SURVIVED", "SURVIVED"), statuses(dir))
    }

    @Test
    fun `system properties, JVM arguments, environment and working directory reach the tests`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText(
            """

            tasks.test {
                systemProperty("mode", "x")
                jvmArgs("-Dspaced=a b \"q\"")
                environment("MODE_ENV", "y")
                workingDir = file("work")
            }
            """.trimIndent(),
        )
        sample.source("work/keep.txt", "")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/SettingsTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            import java.io.File

            class SettingsTest {
                @Test fun property() = assertEquals("x", System.getProperty("mode"))
                @Test fun jvmArgument() = assertEquals("a b \"q\"", System.getProperty("spaced"))
                @Test fun environment() = assertEquals("y", System.getenv("MODE_ENV"))
                @Test fun workingDirectory() = assertEquals("work", File("").absoluteFile.name)
                @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED"), statuses(dir))
    }

    @ParameterizedTest
    @ValueSource(strings = ["5.14.4", "6.1.3"])
    fun `tests excluded by tag stay out as they do under the test task`(junit: String, @TempDir dir: File) {
        val sample = SampleProject(dir, junit)
        File(dir, "build.gradle.kts").appendText("\ntasks.test { useJUnitPlatform { excludeTags(\"slow\") } }\n")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Assertions.fail
            import org.junit.jupiter.api.Tag
            import org.junit.jupiter.api.Test

            class AgeTest {
                @Tag("slow") @Test fun excluded() { fail<Unit>("excluded by the test task") }
                @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED"), statuses(dir))
    }

    @Test
    fun `test classes excluded by pattern stay out, and nested tests still run`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText("\ntasks.test { exclude(\"**/*IT*\") }\n")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeIT.kt",
            """
            import org.junit.jupiter.api.Assertions.fail
            import org.junit.jupiter.api.Test

            class AgeIT {
                @Test fun excluded() { fail<Unit>("excluded by the test task") }
            }
            """,
        )
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Nested
            import org.junit.jupiter.api.Test

            class AgeTest {
                @Nested inner class Adult {
                    @Test fun adult() = assertTrue(isAdult(30))
                }
            }
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED"), statuses(dir))
    }

    @Test
    fun `a classpath added to the test task reaches the tests`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText("\ntasks.test { classpath += files(\"extra\") }\n")
        sample.source("extra/marker.txt", "x")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertNotNull
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class AgeTest {
                @Test fun resource() { assertNotNull(javaClass.getResource("/marker.txt")) }
                @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED"), statuses(dir))
    }

    @Test
    fun `tests come from the classes and classpath the test task points at`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        // JUnit도 이 소스 세트에만 있음. `test` 소스 세트만 보면 테스트도 JUnit도 찾지 못함.
        File(dir, "build.gradle.kts").writeText(
            """
            plugins {
                kotlin("jvm")
                id("io.github.na2te.mutakt")
            }
            val other = sourceSets.create("other") {
                compileClasspath += sourceSets["main"].output
                runtimeClasspath += sourceSets["main"].output
            }
            dependencies {
                "otherImplementation"(platform("org.junit:junit-bom:6.1.3"))
                "otherImplementation"("org.junit.jupiter:junit-jupiter")
            }
            tasks.test {
                useJUnitPlatform()
                testClassesDirs = other.output.classesDirs
                classpath = other.runtimeClasspath
            }
            """.trimIndent(),
        )
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/other/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class AgeTest {
                @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED"), statuses(dir))
    }

    @Test
    fun `tasks the test task depends on run first, but the test task and its finalizers do not`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText(
            """

            val prepare = tasks.register("prepareTest") {
                val out = layout.buildDirectory.file("prepared.txt")
                outputs.file(out)
                doLast { out.get().asFile.writeText("ok") }
            }
            val report = tasks.register("reportTest") { doLast { println("report") } }
            tasks.test {
                dependsOn(prepare)
                finalizedBy(report)
            }
            """.trimIndent(),
        )
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            import java.io.File

            class AgeTest {
                @Test fun prepared() = assertTrue(File("build/prepared.txt").exists())
                @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )

        val result = sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED"), statuses(dir))
        assertEquals(TaskOutcome.SUCCESS, result.task(":prepareTest")?.outcome)
        assertNull(result.task(":test"), result.output)
        assertNull(result.task(":reportTest"), result.output)
    }

    @Test
    fun `a test filter that is not applied is reported`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText("\ntasks.test { filter { includeTestsMatching(\"*AgeTest\") } }\n")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class AgeTest {
                @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )

        val output = sample.gradle("mutate", "-Pmutakt=true").build().output

        assertTrue("test filter" in output && "*AgeTest" in output, output)
    }

    private fun statuses(projectDir: File) = File(projectDir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] }
}
