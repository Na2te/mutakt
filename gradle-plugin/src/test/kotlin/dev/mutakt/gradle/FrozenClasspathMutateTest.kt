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

    /**
     * 프로젝트 안의 jar를 `-javaagent`로 쓰는 프로젝트. 기준 실행의 테스트가 그 jar를 같은 자리에 버전 2로 덮어씀. 다른 빌드가
     * 에이전트를 다시 만든 것과 같음. 뒤 실행이 원본을 읽으면 모든 변이체가 잘못 KILLED가 됨. jar는 `test`가 의존하지 않는
     * 태스크로 먼저 만들어, Gradle 실행 방식의 별도 빌드가 다시 만들어 되돌리지 않음.
     */
    @ParameterizedTest
    @ValueSource(strings = ["junit", "gradle"])
    fun `a -javaagent jar rewritten in place during the run does not change the verdicts`(execution: String, @TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        File(dir, "build.gradle.kts").appendText(
            """

            dependencies { testRuntimeOnly("org.junit.platform:junit-platform-launcher") }
            mutakt { testExecution.set("$execution") }
            val agent = sourceSets.create("agent")
            tasks.register<Jar>("agentJar") {
                from(agent.output)
                destinationDirectory.set(layout.projectDirectory.dir("libs"))
                archiveFileName.set("agent.jar")
                manifest { attributes("Premain-Class" to "agent.Agent") }
            }
            val liveAgent = file("libs/agent.jar")
            tasks.test {
                jvmArgs("-javaagent:${'$'}liveAgent=frozen")
                systemProperty("liveAgent", liveAgent.invariantSeparatorsPath)
            }
            """.trimIndent(),
        )
        sample.source(
            "src/agent/java/agent/Agent.java",
            """
            package agent;
            public final class Agent {
                public static void premain(String options, java.lang.instrument.Instrumentation instrumentation) throws Exception {
                    System.setProperty("agentOptions", options);
                    try (java.io.InputStream in = Agent.class.getResourceAsStream("/agent-version.txt")) {
                        System.setProperty("agentVersion", new String(in.readAllBytes(), "UTF-8"));
                    }
                }
            }
            """,
        )
        sample.source("src/agent/resources/agent-version.txt", "1")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgentTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Test
            import java.io.File
            class AgentTest {
                @Test fun agent() {
                    assertEquals("frozen", System.getProperty("agentOptions"))
                    assertEquals("1", System.getProperty("agentVersion"))
                    if (!System.getProperty("mutakt.mutant").isNullOrEmpty()) return
                    val live = File(System.getProperty("liveAgent"))
                    val rebuilt = java.io.ByteArrayOutputStream().also { out ->
                        java.util.jar.JarFile(live).use { old ->
                            java.util.jar.JarOutputStream(out, old.manifest).use { jar ->
                                jar.putNextEntry(java.util.zip.ZipEntry("agent/Agent.class"))
                                old.getInputStream(old.getEntry("agent/Agent.class")).use { it.copyTo(jar) }
                                jar.closeEntry()
                                jar.putNextEntry(java.util.zip.ZipEntry("agent-version.txt"))
                                jar.write("2".toByteArray())
                                jar.closeEntry()
                            }
                        }
                    }.toByteArray()
                    // 지우거나 옮기지 않고 같은 자리에 덮어씀. 원본을 연 JVM이 있어도 Windows에서 막히지 않음.
                    live.writeBytes(rebuilt)
                }
            }
            """,
        )

        sample.gradle("agentJar").build()
        sample.gradle("mutate", "-Pmutakt=true").build()

        val statuses = File(dir, "build/mutakt/report.tsv").readLines().filter { it.isNotBlank() }.map { it.split('\t')[4] }
        assertTrue(statuses.isNotEmpty() && statuses.all { it == "SURVIVED" }, statuses.toString())
        val liveVersion = java.util.jar.JarFile(File(dir, "libs/agent.jar")).use { jar ->
            jar.getInputStream(jar.getEntry("agent-version.txt")).use { it.readBytes().toString(Charsets.UTF_8) }
        }
        assertEquals("2", liveVersion, "the run without mutants did not rewrite the agent")
        assertFalse(File(dir, "build/tmp/mutate/cp").exists(), "the classpath copy was left behind")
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
