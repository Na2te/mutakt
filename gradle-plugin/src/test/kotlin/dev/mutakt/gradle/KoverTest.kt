package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** Kover를 쓰는 프로젝트에서 변이 실행이 계측은 `test`처럼 받고 일반 커버리지 파일은 건드리지 않는지 봄. */
class KoverTest {
    /**
     * - `auto`: Kover의 doFirst만 있으면 직접 실행을 고름. 그 doFirst는 일반 커버리지 파일을 지우기만 함.
     * - `gradle`: 중첩 빌드가 실제 `test`를 돌려도 Kover의 doFirst가 일반 커버리지 파일을 지우지 않음.
     * - `jacoco`: Kover가 JaCoCo 에이전트를 쓸 때도 같음.
     */
    @ParameterizedTest
    @ValueSource(strings = ["auto", "gradle", "jacoco"])
    fun `mutation runs are instrumented but leave Kover's coverage of the test task alone`(scenario: String, @TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        val build = File(dir, "build.gradle.kts")
        build.writeText(build.readText().replaceFirst("plugins {", "plugins {\n    id(\"org.jetbrains.kotlinx.kover\") version \"0.9.11\""))
        build.appendText(
            """

            // 일반 `test`도 돌리므로 Launcher를 선언함. 샘플은 mutakt가 붙이는지 보려고 일부러 빼 둠.
            dependencies { testRuntimeOnly("org.junit.platform:junit-platform-launcher") }
            mutakt { testExecution.set("${if (scenario == "gradle") "gradle" else "auto"}") }
            ${if (scenario == "jacoco") "kover { useJacoco() }" else ""}
            """.trimIndent(),
        )
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            import java.lang.management.ManagementFactory

            class AgeTest {
                @Test fun instrumented() {
                    val agents = ManagementFactory.getRuntimeMXBean().inputArguments.filter { it.startsWith("-javaagent:") }
                    assertTrue(agents.any { "kover-jvm-agent" in it || "jacoco-coverage-agent" in it }, agents.toString())
                }
                @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )

        sample.gradle("test").build()
        val reports = File(dir, "build/kover/bin-reports").listFiles().orEmpty().toList()
        assertEquals(1, reports.size, reports.toString())
        val coverage = reports.single()
        val bytes = coverage.readBytes()
        val modified = coverage.lastModified()

        val output = sample.gradle("mutate", "-Pmutakt=true").build().output

        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] })
        // 일반 `test`의 커버리지 파일은 지워지거나 다시 쓰이지 않음.
        assertArrayEquals(bytes, coverage.readBytes())
        assertEquals(modified, coverage.lastModified())
        if (scenario != "gradle") assertFalse("separate Gradle build" in output, output)
    }

    /**
     * `test.finalizedBy(koverVerify)`와 최소 커버리지가 있는 프로젝트를 처음(`test` 없이) 변이 테스트함. 변이 실행의 커버리지는
     * `build/tmp/mutate/kover`에 쌓여 검증 태스크가 돌면 일반 커버리지 파일이 없어 0%로 실패함.
     *
     * - `auto`: JaCoCo 보고서처럼 Kover 마무리 태스크만으로는 중첩 빌드를 고르지 않음.
     * - `gradle`: 중첩 빌드가 Kover 마무리 태스크를 돌리지 않음.
     */
    @ParameterizedTest
    @ValueSource(strings = ["auto", "gradle"])
    fun `a Kover verification that finalizes the test task does not fail mutation runs`(mode: String, @TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        val build = File(dir, "build.gradle.kts")
        build.writeText(build.readText().replaceFirst("plugins {", "plugins {\n    id(\"org.jetbrains.kotlinx.kover\") version \"0.9.11\""))
        build.appendText(
            """

            dependencies { testRuntimeOnly("org.junit.platform:junit-platform-launcher") }
            tasks.test { finalizedBy("koverVerify") }
            kover { reports { verify { rule { minBound(1) } } } }
            mutakt { testExecution.set("$mode") }
            """.trimIndent(),
        )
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

        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] })
        if (mode == "auto") assertFalse("separate Gradle build" in output, output)
        // 일반 `test`의 검증은 그대로 돎.
        sample.gradle("test").build()
    }
}
