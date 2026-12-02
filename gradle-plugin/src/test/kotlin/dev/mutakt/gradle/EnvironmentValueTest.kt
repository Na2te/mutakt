package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** `test`에 넣은 환경 변수 값을 `mutate`의 테스트 JVM도 `test`와 같은 글자로 받는지 봄. */
class EnvironmentValueTest {
    @Test
    fun `an eagerly realized mutate task uses the final test environment in both execution modes`(@TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        File(dir, "build.gradle.kts").appendText("\n" + """
            dependencies { testRuntimeOnly("org.junit.platform:junit-platform-launcher") }
            mutakt { testExecution.set(providers.gradleProperty("mode").orElse("auto")) }
            tasks.named("mutate").get()
            afterEvaluate {
                tasks.test {
                    environment("MUTAKT_TEST_PROFILE", "strict")
                    environment.remove("MUTAKT_TEST_FALLBACK")
                }
            }
        """.trimIndent())
        sample.source("src/main/kotlin/Quota.kt", "fun quota() = 7")
        sample.source("src/test/kotlin/QuotaTest.kt", """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Test

            class QuotaTest {
                @Test fun quotaForProfile() {
                    val result = quota()
                    if (System.getenv("MUTAKT_TEST_PROFILE") != "strict" || System.getenv("MUTAKT_TEST_FALLBACK") != null) {
                        assertEquals(7, result)
                    }
                }
            }
        """)
        val shell = System.getenv() + mapOf("MUTAKT_TEST_PROFILE" to "default", "MUTAKT_TEST_FALLBACK" to "1")
        sample.gradle("test", "-Pmutakt=true").withEnvironment(shell + ("MUTAKT_MUTANT" to ":#0")).build()

        for (mode in listOf("junit", "gradle")) {
            sample.gradle("mutate", "-Pmutakt=true", "-Pmode=$mode", "--configuration-cache", "--no-build-cache")
                .withEnvironment(shell).build()
            val row = File(dir, "build/mutakt/report.tsv").readLines().single().split('\t')
            assertEquals("SURVIVED", row[4], mode)
        }
    }

    @Test
    fun `a null, an empty and an unset environment value reach the tests as they do under the test task`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        // Groovy 빌드 스크립트는 없는 셸 변수를 읽어 `null`을 그대로 넣을 수 있음. Kotlin DSL은 null을 막음.
        // 일반 `test`도 돌리므로 Launcher를 선언함. 샘플은 mutakt가 붙이는지 보려고 일부러 빼 둠.
        File(dir, "build.gradle.kts").appendText(
            "\ndependencies { testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\") }\napply(from = \"environment.gradle\")\n",
        )
        sample.source(
            "environment.gradle",
            """
            tasks.named('test') {
                environment 'NULL_ENV', System.getenv('MUTAKT_TEST_MISSING_VARIABLE')
                environment 'EMPTY_ENV', ''
            }
            """,
        )
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/EnvironmentTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Assertions.assertNull
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class EnvironmentTest {
                // Gradle은 값을 String.valueOf로 바꿔 넘겨 null은 네 글자 "null"이 됨.
                @Test fun nullValue() = assertEquals("null", System.getenv("NULL_ENV"))
                @Test fun emptyValue() = assertEquals("", System.getenv("EMPTY_ENV"))
                @Test fun unset() = assertNull(System.getenv("MUTAKT_TEST_MISSING_VARIABLE"))
                @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )
        val shell = System.getenv() - "MUTAKT_TEST_MISSING_VARIABLE"

        // 일반 `test`가 받는 값을 먼저 확인함. 같은 테스트가 `mutate`에서도 통과해야 함.
        sample.gradle("test").withEnvironment(shell).build()
        sample.gradle("mutate", "-Pmutakt=true").withEnvironment(shell).build()

        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] })
    }
}
