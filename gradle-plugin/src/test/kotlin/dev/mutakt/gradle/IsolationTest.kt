package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.abort
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.nio.charset.Charset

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

        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), statuses(dir))
    }

    @Test
    fun `tests do not see the compiler plugin`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        // 컴파일러 플러그인을 만드는 프로젝트는 등록된 플러그인을 ServiceLoader로 확인함. 테스트 JVM에 mutakt
        // 컴파일러 플러그인이 있으면 그 테스트가 기준 실행부터 실패함. 컴파일러 API를 받지 않으려고 등록 파일만 찾음.
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertNull
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class AgeTest {
                @Test fun noCompilerPlugin() {
                    val services = "META-INF/services/org.jetbrains.kotlin.compiler.plugin."
                    assertNull(javaClass.classLoader.getResource(services + "CompilerPluginRegistrar"))
                    assertNull(javaClass.classLoader.getResource(services + "CommandLineProcessor"))
                }
                @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), statuses(dir))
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

        assertEquals(listOf("KILLED", "SURVIVED", "KILLED", "KILLED"), statuses(dir))
    }

    @Test
    fun `a project path with non-ASCII letters and spaces works`(@TempDir dir: File) {
        // 테스트 JVM의 클래스패스를 인자 파일로 넘기는데, java가 그 파일을 플랫폼 기본 인코딩으로 읽음.
        val project = File(dir, nonAsciiName()).apply { mkdirs() }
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

        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), statuses(project))
    }

    @ParameterizedTest
    @ValueSource(strings = ["junit", "gradle"])
    @EnabledOnOs(OS.WINDOWS)
    fun `a temp folder path the code page cannot write works as it does under the test task`(execution: String, @TempDir dir: File) {
        // Windows의 JVM은 java.io.tmpdir을 환경 변수 TMP·TEMP로 정하고, 러너도 test 태스크의 환경 변수로 뜸.
        // é는 한국어 Windows(MS949)에, 한은 영어 Windows(windows-1252)에 없음.
        val encoding = Charset.forName(System.getProperty("native.encoding"))
        val letter = listOf("é", "한").firstOrNull { !encoding.newEncoder().canEncode(it) }
            ?: abort("$encoding can write all the candidate letters")
        File(dir, "tmp-$letter").mkdirs()
        // Gradle 실행 모드의 별도 빌드도 플러그인을 찾도록 실제 배포 좌표로 적용함.
        val sample = SampleProject(dir, published = true)
        // `test`로도 돌려 같은 환경에서 통과함을 보임. Gradle 9의 `test`는 Launcher를 선언해야 돎.
        File(dir, "build.gradle.kts").appendText(
            "\ndependencies { testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\") }\n" +
                "mutakt { testExecution.set(\"$execution\") }\n" +
                "tasks.test { listOf(\"TMP\", \"TEMP\").forEach { environment(it, file(\"tmp-$letter\").path) } }\n",
        )
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        // 임시 파일을 만들지 않아도 JUnit 6의 Launcher가 Flight Recorder 이벤트를 등록하며 임시 디렉터리를 읽음.
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Test
            import java.io.File

            class AgeTest {
                @Test fun adult() {
                    assertEquals("tmp-$letter", File(System.getenv("TMP")).name)
                    assertEquals("tmp-$letter", File(System.getenv("TEMP")).name)
                    File.createTempFile("age", null).delete()
                    assertTrue(isAdult(30))
                }
            }
            """,
        )

        sample.gradle("test", "mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), statuses(dir))
    }

    @Test
    fun `shutdown hooks registered by tests run`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            import java.io.File

            class AgeTest {
                @Test fun adult() {
                    Runtime.getRuntime().addShutdownHook(Thread { File("hook-ran.txt").appendText("x\n") })
                    assertTrue(isAdult(30))
                }
            }
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        // Baseline + four mutants + control + 2 repeats + control for each of the two failing mutants (failureRepeats = 2).
        assertEquals(13, File(dir, "hook-ran.txt").readLines().size)
    }

    @Test
    fun `a hook that never ends or a thread left running is not mistaken for a timeout`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class AgeTest {
                @Test fun adult() {
                    Runtime.getRuntime().addShutdownHook(Thread { Thread.sleep(600_000) })
                    Thread { Thread.sleep(600_000) }.start()
                    assertTrue(isAdult(30))
                }
            }
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), statuses(dir))
    }

    @Test
    fun `a helper process a test leaves running ends with its run`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("src/test/kotlin/Sleeper.kt", "fun main() = Thread.sleep(600_000)")
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            import java.io.File

            class AgeTest {
                @Test fun adult() {
                    val java = ProcessHandle.current().info().command().get()
                    val helper = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), "SleeperKt")
                        .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
                    val started = helper.toHandle().info().startInstant().map { it.toEpochMilli() }.orElse(-1L)
                    File("helper.pid").appendText("${'$'}{helper.pid()} ${'$'}started\n")
                    assertTrue(isAdult(30))
                }
            }
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        val helpers = File(dir, "helper.pid").readLines()
        // 바쁜 PC에서는 끝난 보조 프로세스의 번호를 다른 프로세스가 곧 다시 받음. 시작 시각까지 같아야 같은 프로세스로 봄.
        // 번호만 보면 남지 않은 보조 프로세스를 살아 있다고 보고 남의 프로세스를 끝냄.
        val alive = helpers.mapNotNull { line ->
            val (pid, started) = line.split(" ").map { it.toLong() }
            ProcessHandle.of(pid).filter { handle ->
                val actual = handle.info().startInstant().map { it.toEpochMilli() }.orElse(-1L)
                // 어느 쪽이든 읽지 못했으면 번호만 봄. Linux는 JVM마다 시작 시각이 1초까지 다를 수 있음.
                handle.isAlive && (started < 0 || actual < 0 || kotlin.math.abs(started - actual) <= 1000)
            }.orElse(null)
        }
        // 시작 시각을 양쪽 다 읽어 확실히 같은 프로세스만 끝냄. 확실하지 않으면 남의 프로세스일 수 있어 실패로만 알림.
        alive.filter { handle ->
            val line = helpers.first { it.startsWith("${handle.pid()} ") }
            val started = line.substringAfter(' ').toLong()
            val actual = handle.info().startInstant().map { it.toEpochMilli() }.orElse(-1L)
            started >= 0 && actual >= 0
        }.forEach { it.destroyForcibly() }
        // Baseline + four mutants + control + 2 repeats + control for each of the two failing mutants (failureRepeats = 2).
        assertEquals(13, helpers.size)
        assertEquals(emptyList<Long>(), alive.map { it.pid() })
    }

    @Test
    fun `a test that runs the code in a child JVM kills its mutants`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source(
            "src/main/kotlin/Cli.kt",
            """
            fun isAdult(age: Int) = age >= 18
            fun main(args: Array<String>) = println(if (isAdult(args[0].toInt())) "adult" else "child")
            """,
        )
        // 테스트가 띄운 JVM은 시스템 프로퍼티를 물려받지 못함. 켜진 변이체를 모르면 원래 코드가 돌아 둘 다 살아남음.
        sample.source(
            "src/test/kotlin/CliTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Test

            class CliTest {
                private fun cli(arg: String): String {
                    val java = ProcessHandle.current().info().command().get()
                    val process = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), "CliKt", arg).start()
                    return process.inputStream.bufferedReader().readText().trim()
                }

                @Test fun adult() = assertEquals("adult", cli("18"))
                @Test fun child() = assertEquals("child", cli("17"))
            }
            """,
        )

        // 셸에 남은 번호는 쓰지 않음. 기준 실행의 하위 JVM에서 이 변이체가 켜지면 기준 실행이 실패해 빌드가 멈춤.
        sample.gradle("mutate", "-Pmutakt=true").withEnvironment(System.getenv() + ("MUTAKT_MUTANT" to ":#0")).build()

        assertEquals(List(4) { "KILLED" }, statuses(dir))
    }

    @ParameterizedTest
    @ValueSource(strings = ["removed", "property"])
    fun `a child JVM without MUTAKT_MUTANT runs without the mutant unless it is passed on`(how: String, @TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source(
            "src/main/kotlin/Cli.kt",
            """
            fun isAdult(age: Int) = age >= 18
            fun main(args: Array<String>) = println(if (isAdult(args[0].toInt())) "adult" else "child")
            """,
        )
        // 환경에서 변이 번호를 지운 자식은 시스템 프로퍼티를 직접 넘겨받아야 변이체를 켬. 환경 전체를 비우지 않는 것은
        // Windows JVM이 SystemRoot를 요구하기 때문임.
        val passProperty = if (how == "property") "\"-Dmutakt.mutant=${'$'}{System.getProperty(\"mutakt.mutant\")}\"," else ""
        sample.source(
            "src/test/kotlin/CliTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Test

            class CliTest {
                private fun cli(arg: String): String {
                    val java = ProcessHandle.current().info().command().get()
                    val command = listOf(java, $passProperty "-cp", System.getProperty("java.class.path"), "CliKt", arg)
                    val builder = ProcessBuilder(command)
                    builder.environment().remove("MUTAKT_MUTANT")
                    return builder.start().inputStream.bufferedReader().readText().trim()
                }

                @Test fun adult() = assertEquals("adult", cli("18"))
                @Test fun child() = assertEquals("child", cli("17"))
            }
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(List(4) { if (how == "property") "KILLED" else "SURVIVED" }, statuses(dir))
    }

    private fun statuses(projectDir: File) = File(projectDir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] }
}
