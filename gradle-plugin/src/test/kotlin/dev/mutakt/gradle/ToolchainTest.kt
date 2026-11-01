package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ToolchainTest {
    @Test
    fun `tests run on the JDK of the test task's toolchain`(@TempDir dir: File) {
        val jdk17 = System.getProperty("mutakt.jdk17")
        assumeTrue(jdk17 != null, "needs a JDK 17 on this machine")
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText("\nkotlin { jvmToolchain(17) }\n")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        // Gradle은 다른 JDK(이 테스트를 돌리는 JDK)로 돌고 있음. mutakt가 그 JDK로 테스트를 돌리면 기준 실행이 실패함.
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class AgeTest {
                @Test fun jdk() = assertEquals("17", System.getProperty("java.specification.version"))
                @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )

        sample.gradle(
            "mutate", "-Pmutakt=true",
            "-Porg.gradle.java.installations.paths=$jdk17",
            "-Porg.gradle.java.installations.auto-download=false",
        ).build()

        val statuses = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] }
        assertEquals(listOf("KILLED", "SURVIVED"), statuses)
    }
}
