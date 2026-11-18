package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File

class FrozenClasspathMutateTest {
    /**
     * 루트 밖 included build의 jar를 쓰는 프로젝트. 테스트는 변이체 실행에서 그 jar를 같은 자리에 다른 내용으로 덮어쓰고
     * 그 안의 클래스를 처음 부른 뒤 되돌림. 다른 빌드가 jar를 다시 만드는 사이에 돈 실행과 같음. 원본을 읽으면 모든 변이체가
     * 잘못 KILLED가 됨. 테스트는 변이한 코드를 부르지 않아 얼린 클래스패스에서는 모두 SURVIVED여야 함.
     * 덮어쓴 jar에는 `lib/Answer.class`가 없어서, 아직 열지 않았다면 클래스를 못 찾고 이미 열어 뒀다면 옛 오프셋을 새 바이트에서
     * 읽다 실패함. delete는 POSIX에서 열린 핸들이 계속 읽혀 증명이 안 되므로 쓰지 않음.
     */
    private fun project(dir: File, execution: String): Pair<SampleProject, File> {
        val lib = File(dir, "lib").apply { mkdirs() }
        File(lib, "settings.gradle.kts").writeText("rootProject.name = \"lib\"\n")
        File(lib, "build.gradle.kts").writeText("plugins { `java-library` }\ngroup = \"example\"\nversion = \"1.0\"\n")
        File(lib, "src/main/java/lib/Answer.java").apply { parentFile.mkdirs() }
            .writeText("package lib;\npublic final class Answer { public static int value() { return 42; } }\n")
        val liveJar = File(lib, "build/libs/lib-1.0.jar")
        val sample = SampleProject(File(dir, "project").apply { mkdirs() }, published = true)
        File(sample.dir, "settings.gradle.kts").appendText("\nincludeBuild(\"../lib\")\n")
        File(sample.dir, "build.gradle.kts").appendText(
            """

            dependencies {
                testImplementation("example:lib:1.0")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            }
            mutakt { testExecution.set("$execution") }
            tasks.test { systemProperty("liveJar", "${liveJar.invariantSeparatorsPath}") }
            """.trimIndent(),
        )
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AnswerTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Test
            import java.io.File
            class AnswerTest {
                @Test fun answer() {
                    val live = File(System.getProperty("liveJar"))
                    if (System.getProperty("mutakt.mutant").isNullOrEmpty()) {
                        assertEquals(42, lib.Answer.value())
                        return
                    }
                    val bytes = live.readBytes()
                    val other = java.io.ByteArrayOutputStream().also { out ->
                        java.util.jar.JarOutputStream(out).use { jar ->
                            jar.putNextEntry(java.util.zip.ZipEntry("lib/Other.txt"))
                            jar.write("another build".toByteArray())
                            jar.closeEntry()
                        }
                    }.toByteArray()
                    // delete나 임시 파일+move 금지. 같은 inode에 덮어써야 POSIX에서도 증명됨.
                    live.writeBytes(other)
                    try {
                        assertEquals(42, lib.Answer.value())
                    } finally {
                        live.writeBytes(bytes)
                    }
                }
            }
            """,
        )
        return sample to liveJar
    }

    @ParameterizedTest
    @ValueSource(strings = ["junit", "gradle"])
    fun `an included build's jar rewritten in place during the run does not change the verdicts`(execution: String, @TempDir dir: File) {
        val (sample, liveJar) = project(dir, execution)

        sample.gradle("mutate", "-Pmutakt=true").build()

        val statuses = File(sample.dir, "build/mutakt/report.tsv").readLines().filter { it.isNotBlank() }.map { it.split('\t')[4] }
        assertTrue(statuses.isNotEmpty() && statuses.all { it == "SURVIVED" }, statuses.toString())
        assertTrue(liveJar.isFile, "the test did not restore the jar")
        assertFalse(File(sample.dir, "build/tmp/mutate/cp").exists(), "the classpath copy was left behind")
    }

    @Test
    fun `a test task hook that puts the live classpath back stops mutate instead of judging`(@TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        File(dir, "build.gradle.kts").appendText(
            """

            dependencies { testRuntimeOnly("org.junit.platform:junit-platform-launcher") }
            mutakt { testExecution.set("gradle") }
            // 별도 빌드에서 mutakt가 정한 testClassesDirs를 원래 출력으로 되돌리는 훅.
            val liveTestClasses = files(layout.buildDirectory.dir("classes/kotlin/test"))
            tasks.test { doFirst { testClassesDirs = liveTestClasses } }
            """.trimIndent(),
        )
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            class AgeTest {
                @Test fun adult() = assertTrue(isAdult(18))
            }
            """,
        )

        val output = sample.gradle("mutate", "-Pmutakt=true").buildAndFail().output

        assertTrue("did not run on the classpath copy" in output, output)
        assertFalse(File(dir, "build/mutakt/report.tsv").exists(), "a report was written from live classes")
        assertEquals(false, File(dir, "build/tmp/mutate/cp").exists(), "the classpath copy was left behind")
    }
}
