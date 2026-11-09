package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.io.File

class ToolchainTest {
    // 러너는 테스트 JVM에서 돌아서 Java 11에서도 돌아야 함. JUnit 6은 Java 17 이상이 필요해 11에서는 JUnit 5를 씀.
    @ParameterizedTest
    @CsvSource("17, 6.1.3", "11, 5.14.4")
    fun `tests run on the JDK of the test task's toolchain`(java: Int, junit: String, @TempDir dir: File) {
        val jdk = System.getProperty("mutakt.jdk$java")
        assumeTrue(jdk != null, "needs a JDK $java on this machine")
        val sample = SampleProject(dir, junit)
        File(dir, "build.gradle.kts").appendText("\nkotlin { jvmToolchain($java) }\n")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        // Gradle은 다른 JDK(이 테스트를 돌리는 JDK)로 돌고 있음. mutakt가 그 JDK로 테스트를 돌리면 기준 실행이 실패함.
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class AgeTest {
                @Test fun jdk() = assertEquals("$java", System.getProperty("java.specification.version"))
                @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )

        sample.gradle(
            "mutate", "-Pmutakt=true",
            "-Porg.gradle.java.installations.paths=$jdk",
            "-Porg.gradle.java.installations.auto-download=false",
        ).build()

        val statuses = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] }
        assertEquals(listOf("KILLED", "SURVIVED"), statuses)
    }
}
