package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** 테스트를 실행마다 새 JVM에서 돌려, JVM에 남는 상태나 라이브러리 구성이 판정을 흐리지 않는지 봄. */
class IsolationTest {
    @Test
    fun `tests using kotlin-reflect run as they do under the test task`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText("\ndependencies { testImplementation(kotlin(\"reflect\")) }\n")
        sample.source("src/main/kotlin/Subject.kt", "class Subject { fun isAdult(age: Int) = age >= 18 }")
        sample.source(
            "src/test/kotlin/SubjectTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class SubjectTest {
                @Test fun members() = assertTrue(Subject::class.members.any { it.name == "isAdult" })
                @Test fun adult() = assertTrue(Subject().isAdult(30))
            }
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED"), statuses(dir))
    }

    @Test
    fun `a JDBC driver registered by one run does not break the next`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText("\ndependencies { testImplementation(\"com.h2database:h2:2.5.252\") }\n")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        // DB 테스트는 변이와 무관함. 실행끼리 JVM을 같이 쓰면 둘째 실행부터 드라이버를 못 찾아 실패하고, 18을 확인하지
        // 않아 살아남아야 할 경계 변이체까지 잡힌 것으로 나옴.
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertFalse
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            import java.sql.DriverManager

            class AgeTest {
                @Test fun db() = DriverManager.getConnection("jdbc:h2:mem:t").use { assertTrue(it.createStatement().execute("select 1")) }
                @Test fun adult() = assertTrue(isAdult(30))
                @Test fun child() = assertFalse(isAdult(10))
            }
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED"), statuses(dir))
    }

    @Test
    fun `a project path with Korean letters and spaces works`(@TempDir dir: File) {
        // 테스트 JVM의 클래스패스를 인자 파일로 넘기는데, java가 그 파일을 플랫폼 기본 인코딩으로 읽음.
        val project = File(dir, "한글 경로").apply { mkdirs() }
        val sample = SampleProject(project)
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

        assertEquals(listOf("KILLED", "SURVIVED"), statuses(project))
    }

    private fun statuses(projectDir: File) = File(projectDir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] }
}
