package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** `-Pmutakt=true`가 사용자 모듈에 붙이는 런타임이 그 모듈의 Java 대상 버전·kotlin-stdlib 버전과 부딪치지 않는지 봄. */
class RuntimeDependencyTest {
    @Test
    fun `a module targeting Java 8 can be mutated`(@TempDir dir: File) {
        // JUnit 6은 Java 17 이상이 필요해 JUnit 5를 씀.
        val sample = SampleProject(dir, "5.14.4")
        File(dir, "build.gradle.kts").appendText(
            """

            java {
                sourceCompatibility = JavaVersion.VERSION_1_8
                targetCompatibility = JavaVersion.VERSION_1_8
            }
            kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_1_8) } }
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

        sample.gradle("mutate", "-Pmutakt=true").build()

        val statuses = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] }
        assertEquals(listOf("KILLED", "SURVIVED"), statuses)
    }

    @Test
    fun `the kotlin-stdlib version the module pins stays in the mutation build`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText("\nkotlin { coreLibrariesVersion = \"1.9.25\" }\n")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        // 기준 실행과 변이체 실행 모두 고정한 stdlib에서 돌아야 함. 버전이 바뀌면 기준 실행이 실패함.
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class AgeTest {
                @Test fun stdlib() = assertEquals(KotlinVersion(1, 9, 25), KotlinVersion.CURRENT)
                @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        val statuses = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] }
        assertEquals(listOf("KILLED", "SURVIVED"), statuses)
    }
}
