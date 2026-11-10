package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ParallelRunsTest {
    @Test
    fun `parallel runs give the same report as one at a time`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source(
            "src/main/kotlin/Rules.kt",
            """
            fun isAdult(age: Int) = age >= 18
            fun isSenior(age: Int) = age >= 65
            fun isChild(age: Int) = age < 13
            """,
        )
        // 경계를 확인하지 않는 테스트가 있어 잡힌 변이체와 살아남은 변이체가 섞임.
        sample.source(
            "src/test/kotlin/RulesTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertFalse
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class RulesTest {
                @Test fun adult() { assertTrue(isAdult(18)); assertFalse(isAdult(17)) }
                @Test fun senior() = assertTrue(isSenior(70))
                @Test fun child() { assertTrue(isChild(5)); assertFalse(isChild(20)) }
            }
            """,
        )
        val report = File(dir, "build/mutakt/report.tsv")

        val oneAtATime = sample.gradle("mutate", "-Pmutakt=true").build().output
        val sequential = report.readLines()
        File(dir, "build.gradle.kts").appendText("\nmutakt { maxParallelForks = 3 }\n")
        val parallel = sample.gradle("mutate", "-Pmutakt=true").build().output

        assertEquals(sequential, report.readLines())
        // 판정은 다섯째 열임. 맨 끝 열은 열 번호라 줄 끝으로 판정을 볼 수 없음.
        val statuses = sequential.map { it.split('\t')[4] }
        assertTrue("KILLED" in statuses && "SURVIVED" in statuses, sequential.toString())
        assertFalse("test JVMs at once" in oneAtATime, oneAtATime)
        assertTrue("running up to 3 test JVMs at once" in parallel, parallel)
    }

    @Test
    fun `mutate tasks of different modules take turns under --parallel`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        val modules = listOf("a", "b")
        for (module in modules) {
            sample.module(module)
            sample.source("$module/src/main/kotlin/Unused.kt", "fun unused(x: Int) = x >= 1")
            // README가 권하듯 worker 번호로 고른 파일을 3초 동안 잠가 둠. 같은 번호의 테스트 JVM이 동시에 돌면 한쪽이 실패함.
            sample.source(
                "$module/src/test/kotlin/WorkerFileTest.kt",
                """
                import java.io.File
                import java.nio.channels.FileChannel
                import java.nio.file.StandardOpenOption.CREATE
                import java.nio.file.StandardOpenOption.WRITE
                import org.junit.jupiter.api.Test

                class WorkerFileTest {
                    @Test fun holdsFile() {
                        val file = File("../worker-" + System.getProperty("org.gradle.test.worker") + ".lock")
                        FileChannel.open(file.toPath(), CREATE, WRITE).use { channel ->
                            checkNotNull(channel.tryLock()) { "another test JVM holds " + file }
                            Thread.sleep(3000)
                        }
                    }
                }
                """,
            )
        }

        sample.gradle(":a:mutate", ":b:mutate", "-Pmutakt=true", "--parallel").build()

        // 테스트가 부르지 않는 코드라 모두 살아남아야 함.
        for (module in modules) {
            val statuses = File(dir, "$module/build/mutakt/report.tsv").readLines().map { it.split('\t')[4] }
            assertEquals(listOf("SURVIVED", "SURVIVED"), statuses, module)
        }
    }

    @Test
    fun `fewer than one parallel run fails with a message`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText("\nmutakt { maxParallelForks = 0 }\n")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")

        val output = sample.gradle("mutate", "-Pmutakt=true").buildAndFail().output

        assertTrue("maxParallelForks must be at least 1" in output, output)
    }
}
