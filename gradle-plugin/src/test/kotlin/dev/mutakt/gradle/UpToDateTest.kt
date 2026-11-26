package dev.mutakt.gradle

import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File

/** `test` 태스크의 환경이 바뀌면 `mutate`가 이전 판정을 재사용하지 않는지 봄. 재사용하면 틀린 점수가 조용히 남음. */
class UpToDateTest {
    // 경계값까지 확인하면 경계 변이체도 잡힘.
    private val weak = listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED")
    private val strong = listOf("KILLED", "KILLED", "SURVIVED", "KILLED")

    /** [strict]가 참일 때만 경계값까지 확인하는 테스트를 가진 프로젝트. 별도 빌드로 `test`를 돌리면 [published]여야 함. */
    private fun project(dir: File, strict: String, published: Boolean = false): SampleProject {
        val sample = SampleProject(dir, published = published)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            import java.io.File

            class AgeTest {
                @Test fun adult() {
                    assertTrue(isAdult(30))
                    if ($strict) assertTrue(isAdult(18))
                }
            }
            """,
        )
        return sample
    }

    private fun assertRan(result: BuildResult, dir: File, expected: List<String>) {
        assertEquals(TaskOutcome.SUCCESS, result.task(":mutate")?.outcome, result.output)
        assertEquals(expected, statuses(dir))
    }

    @Test
    fun `an environment variable set in the build script`(@TempDir dir: File) {
        val sample = project(dir, "System.getenv(\"STRICT\") == \"1\"")
        File(dir, "build.gradle.kts").appendText("\ntasks.test { environment(\"STRICT\", providers.gradleProperty(\"strict\").get()) }\n")

        assertRan(sample.gradle("mutate", "-Pmutakt=true", "-Pstrict=0").build(), dir, weak)
        val same = sample.gradle("mutate", "-Pmutakt=true", "-Pstrict=0").build()
        assertEquals(TaskOutcome.UP_TO_DATE, same.task(":mutate")?.outcome, same.output)
        assertRan(sample.gradle("mutate", "-Pmutakt=true", "-Pstrict=1").build(), dir, strong)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `an environment variable of the shell`(configurationCache: Boolean, @TempDir dir: File) {
        // `test`에서 정한 FIXED와 뺀 DROPPED는 셸 값보다 앞섬.
        val sample = project(
            dir,
            "System.getenv(\"STRICT\") == \"1\" && System.getenv(\"FIXED\") == \"1\" && System.getenv(\"DROPPED\") == null",
        )
        File(dir, "build.gradle.kts").appendText("\ntasks.test { environment(\"FIXED\", \"1\"); environment.remove(\"DROPPED\") }\n")
        val shell = System.getenv() + mapOf("FIXED" to "0", "DROPPED" to "x")

        assertRan(sample.gradle(*mutate(configurationCache)).withEnvironment(shell + ("STRICT" to "0")).build(), dir, weak)
        val strict = sample.gradle(*mutate(configurationCache)).withEnvironment(shell + ("STRICT" to "1")).build()

        // 부모 환경이 바뀌면 구성을 다시 계산해 명시적 값/삭제와 물려받은 값을 구별함.
        assertRan(strict, dir, strong)
    }

    @ParameterizedTest
    @ValueSource(strings = ["no-cache", "configuration-cache", "build-cache"])
    fun `a shell value the nested build reads before the test task overrides it`(option: String, @TempDir dir: File) {
        // Gradle 실행 방식의 별도 빌드는 셸 환경을 그대로 받음. 그 빌드의 doFirst는 `test`가 덮어쓰는 변수도 셸 값으로 읽음.
        val sample = project(dir, "System.getProperty(\"strict\") == \"1\"", published = true)
        File(dir, "build.gradle.kts").appendText("\n" + """
            tasks.test {
                environment("STRICT", "worker")
                doFirst { (this as Test).systemProperty("strict", System.getenv("STRICT") ?: "") }
            }
            tasks.named("mutate") { outputs.cacheIf { true } }
        """.trimIndent())
        File(dir, "settings.gradle.kts").appendText("\nbuildCache { local { directory = file(\"build-cache\") } }\n")
        val args = mutate(option == "configuration-cache") + if (option == "build-cache") arrayOf("--build-cache") else emptyArray()
        fun run(strict: String) = sample.gradle(*args).withEnvironment(System.getenv() + ("STRICT" to strict)).build()

        val weakRun = run("0")
        assertEquals(TaskOutcome.SUCCESS, weakRun.task(":mutate")?.outcome, weakRun.output)
        assertEquals(weak, statuses(dir))
        // 캐시에서 꺼내 오는지 보려고 지난 결과를 지움. 남겨 두면 UP-TO-DATE를 먼저 봄.
        if (option == "build-cache") listOf("report.tsv", "run-metadata.tsv").forEach { File(dir, "build/mutakt/$it").delete() }
        val strictRun = run("1")
        assertEquals(strong, statuses(dir), strictRun.output)
        assertEquals(TaskOutcome.SUCCESS, strictRun.task(":mutate")?.outcome, strictRun.output)
    }

    @Test
    fun `an explicitly assigned shell value survives a parent environment change`(@TempDir dir: File) {
        val sample = project(dir, "System.getenv(\"FIXED\") == \"1\"")
        File(dir, "build.gradle.kts").appendText("\ntasks.test { environment(\"FIXED\", \"1\") }\n")
        sample.gradle(*mutate(true)).withEnvironment(System.getenv() + ("FIXED" to "1")).build()
        val changed = sample.gradle(*mutate(true)).withEnvironment(System.getenv() + ("FIXED" to "0")).build()
        assertEquals(strong, statuses(dir), changed.output)
        assertEquals(TaskOutcome.UP_TO_DATE, changed.task(":mutate")?.outcome, changed.output)
    }

    @Test
    fun `a newly inherited variable is still removed when reconfiguring a cached build`(@TempDir dir: File) {
        val sample = project(dir, "System.getenv(\"DROPPED\") == null")
        File(dir, "build.gradle.kts").appendText("\ntasks.test { environment.remove(\"DROPPED\") }\n")
        sample.gradle(*mutate(true)).withEnvironment(System.getenv() - "DROPPED").build()
        val changed = sample.gradle(*mutate(true)).withEnvironment(System.getenv() + ("DROPPED" to "new")).build()
        assertEquals(strong, statuses(dir), changed.output)
        assertEquals(TaskOutcome.UP_TO_DATE, changed.task(":mutate")?.outcome, changed.output)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `shell variables that follow the directory, the terminal or an agent or IDE session do not make it run again`(
        configurationCache: Boolean,
        @TempDir dir: File,
    ) {
        val sample = project(dir, "false")
        val windows = System.getProperty("os.name").startsWith("Windows")
        // `cd`, 하위 폴더 실행, 새 터미널 탭, 실패한 명령만으로 셸이 바꾸는 변수. `=`로 시작하는 이름은 Windows의 cmd.exe만 넣음.
        fun shell(n: Int) = System.getenv() + mapOf(
            "OLDPWD" to "/a$n", "PWD" to "/b$n", "SHLVL" to "$n", "_" to "/bin/c$n",
            "WT_SESSION" to "$n", "TERM_SESSION_ID" to "$n", "ITERM_SESSION_ID" to "$n", "TMUX_PANE" to "%$n",
            "MUTAKT_MUTANT" to "unused#$n",
            "CLAUDE_CODE_SESSION_ID" to "s$n", "CLAUDE_PID" to "$n", "CLAUDECODE" to "$n", "CODEX_COMPANION_SESSION_ID" to "s$n",
            "PASEO_AGENT_ID" to "a$n", "VSCODE_IPC_HOOK_CLI" to "/ipc$n", "SESSIONNAME" to "s$n",
            "AI_AGENT" to "claude-code_2-1-$n" + "_agent", "EFC_${n}_123" to "1",
        ) + if (windows) mapOf("=Q:" to "Q:\\$n", "=ExitCode" to "0000000$n") else emptyMap()

        sample.gradle(*mutate(configurationCache)).withEnvironment(shell(1)).build()
        val again = sample.gradle(*mutate(configurationCache)).withEnvironment(shell(2)).build()

        assertEquals(TaskOutcome.UP_TO_DATE, again.task(":mutate")?.outcome, again.output)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a variable ignored in the build script does not make it run again, another one still does`(
        configurationCache: Boolean,
        @TempDir dir: File,
    ) {
        val sample = project(dir, "System.getenv(\"STRICT\") == \"1\"")
        File(dir, "build.gradle.kts").appendText("\nmutakt { ignoredEnvironmentVariables.add(\"MY_SESSION_*\") }\n")
        val shell = System.getenv() + ("STRICT" to "0")

        assertRan(sample.gradle(*mutate(configurationCache)).withEnvironment(shell + ("MY_SESSION_TOKEN" to "1")).build(), dir, weak)
        val same = sample.gradle(*mutate(configurationCache)).withEnvironment(shell + ("MY_SESSION_TOKEN" to "2")).build()
        assertEquals(TaskOutcome.UP_TO_DATE, same.task(":mutate")?.outcome, same.output)

        val strict = sample.gradle(*mutate(configurationCache))
            .withEnvironment(System.getenv() + mapOf("STRICT" to "1", "MY_SESSION_TOKEN" to "2")).build()
        assertRan(strict, dir, strong)
    }

    @Test
    fun `a variable the build sets on the test task counts even if its name is ignored by default`(@TempDir dir: File) {
        val sample = project(dir, "System.getenv(\"CLAUDE_FLAG\") == \"1\"")
        // Gradle 속성으로 바꿈. 셸 변수로 바꾸면 그 변수 자체가 지문에 들어가 이 검사가 헛돎.
        File(dir, "build.gradle.kts")
            .appendText("\ntasks.test { environment(\"CLAUDE_FLAG\", providers.gradleProperty(\"flag\").get()) }\n")

        assertRan(sample.gradle("mutate", "-Pmutakt=true", "-Pflag=0").build(), dir, weak)
        assertRan(sample.gradle("mutate", "-Pmutakt=true", "-Pflag=1").build(), dir, strong)
    }

    @Test
    fun `an ignored variable still reaches the test JVM`(@TempDir dir: File) {
        val sample = project(dir, "System.getenv(\"MY_SESSION_TOKEN\") == \"seen\"")
        File(dir, "build.gradle.kts").appendText("\nmutakt { ignoredEnvironmentVariables.add(\"MY_SESSION_*\") }\n")

        val result = sample.gradle("mutate", "-Pmutakt=true").withEnvironment(System.getenv() + ("MY_SESSION_TOKEN" to "seen")).build()

        assertRan(result, dir, strong)
    }

    @Test
    fun `the working directory`(@TempDir dir: File) {
        val sample = project(dir, "File(\"strict.txt\").readText() == \"1\"")
        File(dir, "build.gradle.kts").appendText("\ntasks.test { workingDir = file(providers.gradleProperty(\"wd\").get()) }\n")
        sample.source("a/strict.txt", "0")
        sample.source("b/strict.txt", "1")

        assertRan(sample.gradle("mutate", "-Pmutakt=true", "-Pwd=a").build(), dir, weak)
        assertRan(sample.gradle("mutate", "-Pmutakt=true", "-Pwd=b").build(), dir, strong)
    }

    @Test
    fun `a file declared as an input of the test task`(@TempDir dir: File) {
        val sample = project(dir, "File(\"strict.txt\").readText() == \"1\"")
        File(dir, "build.gradle.kts").appendText("\ntasks.test { inputs.file(\"strict.txt\") }\n")
        val data = sample.source("strict.txt", "0")

        assertRan(sample.gradle("mutate", "-Pmutakt=true").build(), dir, weak)
        data.writeText("1")
        assertRan(sample.gradle("mutate", "-Pmutakt=true").build(), dir, strong)
    }

    @Test
    fun `environment values do not end up in Gradle's execution history`(@TempDir dir: File) {
        val sample = project(dir, "false")
        val secret = "s3cr3t-value-of-a-token"

        sample.gradle("mutate", "-Pmutakt=true").withEnvironment(System.getenv() + ("TOKEN" to secret)).build()

        val history = File(dir, ".gradle").walkTopDown().filter { it.isFile && it.name.startsWith("executionHistory") }.toList()
        assertEquals(true, history.isNotEmpty(), "no execution history found")
        assertEquals(emptyList<File>(), history.filter { secret in it.readBytes().toString(Charsets.ISO_8859_1) })
    }

    private fun mutate(configurationCache: Boolean) =
        arrayOf("mutate", "-Pmutakt=true", if (configurationCache) "--configuration-cache" else "--no-configuration-cache")

    private fun statuses(projectDir: File) = File(projectDir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] }
}
