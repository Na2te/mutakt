package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.io.File

class VerdictReliabilityTest {
    @ParameterizedTest
    @CsvSource("junit,crash,CRASHED", "gradle,crash,CRASHED", "junit,flaky,UNSTABLE")
    fun `unresolved runs never publish a percentage`(execution: String, scenario: String, status: String, @TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        File(dir, "build.gradle.kts").appendText("""

            dependencies { testRuntimeOnly("org.junit.platform:junit-platform-launcher") }
            mutakt { testExecution.set("$execution") }
        """)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("src/test/kotlin/AgeTest.kt", """
            import org.junit.jupiter.api.Test
            import java.io.File
            class AgeTest {
                @Test fun adult() {
                    isAdult(30)
                    val mutant = System.getProperty("mutakt.mutant", "")
                    if (mutant.isEmpty()) return
                    if ("$scenario" == "crash") {
                        println("mutakt crash fixture marker")
                        Runtime.getRuntime().halt(19)
                    }
                    val name = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(mutant.toByteArray())
                    if (File("verification-" + name).createNewFile()) error("first run only")
                }
            }
        """)
        val result = sample.gradle("mutate", "-Pmutakt=true").build()
        val rows = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t') }
        assertEquals(List(4) { status }, rows.map { it[4] })
        assertTrue("4 unresolved, score unavailable" in result.output, result.output)
        assertFalse(Regex("score \\d+%").containsMatchIn(result.output), result.output)
        if (scenario == "crash") {
            val logs = File(dir, "build/tmp/mutate/crashes").listFiles().orEmpty()
            assertEquals(4, logs.size)
            assertTrue(logs.all { it.length() <= 65_536L })
            if (execution == "junit") assertTrue(logs.all { "mutakt crash fixture marker" in it.readText() })
        }
    }

    @Test
    fun `a nested build that fails before the tests of one mutant leaves only that mutant crashed`(@TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        // 별도 빌드 하나에서만 환경 탓에 실패하는 준비 태스크를 흉내 냄. 테스트는 시작하지 않음.
        File(dir, "build.gradle.kts").appendText("""

            dependencies { testRuntimeOnly("org.junit.platform:junit-platform-launcher") }
            mutakt { testExecution.set("gradle") }
            val prepareTestData = tasks.register("prepareTestData") {
                outputs.upToDateWhen { false }
                doLast {
                    if (System.getenv("MUTAKT_MUTANT") == ":#1") throw GradleException("simulated preparation failure")
                }
            }
            tasks.test { dependsOn(prepareTestData) }
        """)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("src/test/kotlin/AgeTest.kt", """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            class AgeTest {
                @Test fun adult() = assertTrue(isAdult(30))
            }
        """)

        val result = sample.gradle("mutate", "-Pmutakt=true").build()

        val rows = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t') }
        assertEquals(listOf("KILLED", "CRASHED", "SURVIVED", "KILLED"), rows.map { it[4] })
        assertTrue("1 unresolved, score unavailable" in result.output, result.output)
        assertFalse(Regex("score \\d+%").containsMatchIn(result.output), result.output)
        // 그 실행의 진단 로그를 가리킴. 기준 실행 로그는 이 실패와 상관없음.
        val log = File(dir, "build/tmp/mutate/crashes").listFiles().orEmpty().single()
        assertTrue("simulated preparation failure" in log.readText(), log.readText())
        assertTrue(log.name in result.output && "before the test task started its tests" in result.output, result.output)
        assertFalse("baseline.log" in result.output, result.output)
        assertTrue(rows[1].drop(6).any { "nested Gradle build ended before the test task started its tests" in it }, rows[1].toString())
    }
}
