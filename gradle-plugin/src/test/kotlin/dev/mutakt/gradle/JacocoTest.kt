package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** JaCoCo 플러그인을 쓰는 프로젝트에서 `mutate`의 테스트 JVM이 JaCoCo 에이전트 없이 도는지 봄. */
class JacocoTest {
    @Test
    fun `JaCoCo runtime works after clean without touching normal coverage, other agents reach the tests`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        // 다른 에이전트는 Mockito 안내처럼 `jvmArgs`로 넣음.
        File(dir, "build.gradle.kts").appendText(
            """

            apply(plugin = "jacoco")
            val agent = configurations.create("agent")
            dependencies { "agent"("net.bytebuddy:byte-buddy-agent:1.17.8") }
            tasks.test { jvmArgs("-javaagent:" + agent.asPath) }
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
                @Test fun agents() {
                    val agents = ManagementFactory.getRuntimeMXBean().inputArguments.filter { it.startsWith("-javaagent:") }
                    assertTrue(agents.size == 2 && agents.any { "byte-buddy-agent" in it }, agents.toString())
                    val runtime = Class.forName("org.jacoco.agent.rt.RT").getMethod("getAgent").invoke(null)
                    val api = Class.forName("org.jacoco.agent.rt.IAgent")
                    val data = api.getMethod("getExecutionData", Boolean::class.javaPrimitiveType).invoke(runtime, false) as ByteArray
                    assertTrue(data.isNotEmpty())
                    api.getMethod("dump", Boolean::class.javaPrimitiveType).invoke(runtime, false)
                }
                @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )

        // 구성 캐시는 구성을 저장할 때 `test`의 JVM 인자를 읽음. JaCoCo는 그때 에이전트 jar를 빌드 디렉터리에 풀어 둠.
        // 뒤이은 `clean`이 그 jar를 지움.
        sample.gradle("clean", "mutate", "-Pmutakt=true", "--configuration-cache").build()
        sample.gradle("clean", "mutate", "-Pmutakt=true", "--configuration-cache").build()

        assertEquals(listOf("KILLED", "SURVIVED"), statuses(dir))
        // 변이체를 돌린 커버리지가 `test`의 커버리지 파일에 쌓이지 않음.
        assertFalse(File(dir, "build/jacoco/test.exec").exists())
    }

    private fun statuses(projectDir: File) = File(projectDir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] }
}
