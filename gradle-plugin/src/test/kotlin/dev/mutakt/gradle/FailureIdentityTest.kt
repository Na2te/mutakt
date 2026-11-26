package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.util.concurrent.TimeUnit

class FailureIdentityTest {
    private fun sample(dir: File, execution: String, settings: String = ""): SampleProject {
        val sample = SampleProject(dir, published = true)
        File(dir, "build.gradle.kts").appendText("\nmutakt { testExecution.set(\"$execution\"); $settings }\n")
        sample.source("src/main/kotlin/A.kt", "fun number(n: Int): Int = n")
        return sample
    }

    private fun report(dir: File) = File(dir, "build/mutakt/report.tsv").readLines().single().split('\t')

    @ParameterizedTest
    @ValueSource(strings = ["gradle", "junit"])
    fun `a display name that changes between runs does not make a kill unstable`(execution: String, @TempDir dir: File) {
        val sample = sample(dir, execution)
        sample.source("src/test/kotlin/ATest.kt", """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.DynamicTest
            import org.junit.jupiter.api.TestFactory
            import org.junit.jupiter.params.ParameterizedTest
            import org.junit.jupiter.params.provider.MethodSource
            class Label { override fun toString() = "volatile-" + java.util.UUID.randomUUID() }
            class ATest {
                @ParameterizedTest @MethodSource("labels")
                fun each(label: Label) = assertEquals(2, number(2))
                @TestFactory
                fun dynamic() = listOf(DynamicTest.dynamicTest("volatile-" + java.util.UUID.randomUUID()) { assertEquals(3, number(3)) })
                companion object { @JvmStatic fun labels() = listOf(Label()) }
            }
        """)
        sample.gradle("mutate", "-Pmutakt=true").build()
        val row = report(dir)
        assertEquals("KILLED", row[4], row.toString())
        assertEquals(2, row.size - 6, row.toString())
        assertTrue(row.none { "volatile-" in it }, row.toString())
    }

    @ParameterizedTest
    @ValueSource(strings = ["gradle", "junit"])
    fun `a different invocation failing in the repeat is still unstable`(execution: String, @TempDir dir: File) {
        val sample = sample(dir, execution)
        val turns = File(dir, "turns.txt").absolutePath.replace('\\', '/')
        // 변이체가 켜진 JVM마다 실패하는 호출이 [1]과 [2]를 번갈아 바뀜.
        sample.source("src/test/kotlin/ATest.kt", """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.params.ParameterizedTest
            import org.junit.jupiter.params.provider.ValueSource
            import java.io.File
            class ATest {
                @ParameterizedTest @ValueSource(ints = [0, 1])
                fun each(invocation: Int) { if (invocation == turn) assertEquals(2, number(2)) }
                companion object {
                    val turn = if (number(2) == 2) -1 else {
                        val file = File("$turns")
                        val seen = if (file.exists()) file.readText().trim().toInt() else 0
                        file.writeText((seen + 1).toString())
                        seen % 2
                    }
                }
            }
        """)
        sample.gradle("mutate", "-Pmutakt=true").build()
        val row = report(dir)
        assertEquals("UNSTABLE", row[4], row.toString())
        assertTrue(row.any { "the isolated repeat did not reproduce the same test failures" in it }, row.toString())
    }

    @Test
    fun `Gradle execution records 10000 running tests without a new file per test`(@TempDir dir: File) {
        val sample = sample(dir, "gradle")
        // 변이체가 살아남아 테스트는 기준 실행과 변이 실행, 두 번만 돎.
        sample.source("src/test/kotlin/ATest.kt", """
            import org.junit.jupiter.api.DynamicTest
            import org.junit.jupiter.api.TestFactory
            class ATest {
                @TestFactory
                fun many() = (1..10_000).map { DynamicTest.dynamicTest("n" + it) {} }
            }
        """)
        sample.gradle("testClasses", "-Pmutakt=true").build()
        val start = System.nanoTime()
        sample.gradle("mutate", "-Pmutakt=true").build()
        val seconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start)
        println("mutate with 10000 dynamic tests in Gradle execution: $seconds s")
        assertEquals("SURVIVED", report(dir)[4])
        // 테스트마다 파일을 새로 쓰고 이름을 바꾸던 때는 백신이 있는 Windows에서 실행마다 1분 넘게 더 걸렸음.
        assertTrue(seconds < 150, "mutate took $seconds s")
    }
}
