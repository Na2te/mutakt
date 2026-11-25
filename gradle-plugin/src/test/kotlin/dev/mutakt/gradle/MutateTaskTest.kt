package dev.mutakt.gradle

import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File

class MutateTaskTest {
    @ParameterizedTest
    @ValueSource(strings = ["5.14.4", "6.1.3"])
    fun `reports which mutants the tests kill`(junit: String, @TempDir dir: File) {
        val sample = SampleProject(dir, junit)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        // 경계값 18을 확인하지 않아 경계 변이체가 살아남음.
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertFalse
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class AgeTest {
                @Test fun adult() = assertTrue(isAdult(30))
                @Test fun child() = assertFalse(isAdult(10))
            }
            """,
        )

        val output = sample.gradle("mutate", "-Pmutakt=true").build().output

        val statuses = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t').let { row -> row[1] to row[4] } }
        assertEquals(listOf("NegateComparison" to "KILLED", "ConditionalBoundary" to "SURVIVED",
            "TrueReturn" to "KILLED", "FalseReturn" to "KILLED"), statuses)
        assertTrue("survived  src/main/kotlin/Age.kt:1:29  ConditionalBoundary" in output, output)
    }

    @Test
    fun `survivors show their path in the project, line and column`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        // 이름이 같은 두 파일에 비교가 둘인 줄이 하나씩 있음. 경계값을 확인하지 않아 비교마다 경계 변이체가 살아남음.
        // 둘 다 참인 경우만 확인해 `&&`를 `||`로 바꾸거나 true를 반환하는 변이체도 살아남음.
        listOf("a", "b").forEach {
            sample.source("src/main/kotlin/$it/Util.kt", "package $it\nfun inRange(x: Int, y: Int) = x > 0 && y > 0")
        }
        sample.source(
            "src/test/kotlin/UtilTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class UtilTest {
                @Test fun inA() = assertTrue(a.inRange(1, 1))
                @Test fun inB() = assertTrue(b.inRange(1, 1))
            }
            """,
        )

        val output = sample.gradle("mutate", "-Pmutakt=true").build().output

        // 파일을 컴파일하는 순서에 기대지 않게 정렬해 비교함.
        val survivors = output.lines().filter { it.startsWith("  survived  ") }.sorted()
        assertEquals(
            listOf(
                "  survived  src/main/kotlin/a/Util.kt:2:31  TrueReturn",
                "  survived  src/main/kotlin/a/Util.kt:2:33  ConditionalBoundary",
                "  survived  src/main/kotlin/a/Util.kt:2:37  ReplaceLogical",
                "  survived  src/main/kotlin/a/Util.kt:2:42  ConditionalBoundary",
                "  survived  src/main/kotlin/b/Util.kt:2:31  TrueReturn",
                "  survived  src/main/kotlin/b/Util.kt:2:33  ConditionalBoundary",
                "  survived  src/main/kotlin/b/Util.kt:2:37  ReplaceLogical",
                "  survived  src/main/kotlin/b/Util.kt:2:42  ConditionalBoundary",
            ),
            survivors,
            output,
        )
    }

    @Test
    fun `logic in an init block is judged like any other code`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source(
            "src/main/kotlin/Account.kt",
            """
            class Account(age: Int) {
                val adult: Boolean
                init { adult = age >= 18 }
            }
            """,
        )
        sample.source(
            "src/test/kotlin/AccountTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class AccountTest {
                @Test fun adult() = assertTrue(Account(30).adult)
            }
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        val statuses = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] }
        assertEquals(listOf("KILLED", "SURVIVED"), statuses)
    }

    @Test
    fun `state left by an earlier run does not hide a mutant`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        // lazy 값은 처음 읽을 때 한 번만 계산됨. 실행끼리 클래스를 같이 쓰면 기준 실행 때 원래 코드로 계산된 값이
        // 남아, 변이체를 켜도 테스트가 바뀐 동작을 보지 못함.
        sample.source(
            "src/main/kotlin/Limit.kt",
            """val limit: Int by lazy { if (System.getProperty("none") == null) 18 else 0 }""",
        )
        sample.source(
            "src/test/kotlin/LimitTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Test

            class LimitTest {
                @Test fun limit() = assertEquals(18, limit)
            }
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        val statuses = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] }
        assertEquals(listOf("KILLED"), statuses)
    }

    @Test
    fun `stops when no test passes without mutants`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Disabled
            import org.junit.jupiter.api.Test

            class AgeTest {
                @Disabled @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )

        val output = sample.gradle("mutate", "-Pmutakt=true").buildAndFail().output

        assertTrue("no test passed" in output, output)
    }

    @Test
    fun `a module without mutation points finishes normally`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Add.kt", "fun add(a: Int, b: Int) = a.toString() + b.toString()")
        sample.source(
            "src/test/kotlin/AddTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Test

            class AddTest {
                @Test fun add() = assertEquals("12", add(1, 2))
            }
            """,
        )

        val output = sample.gradle("mutate", "-Pmutakt=true").build().output

        assertTrue("no mutation points found" in output, output)
    }

    @Test
    fun `results of mutants that no longer exist are not left behind`(@TempDir dir: File) {
        val sample = SampleProject(dir)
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
        val report = File(dir, "build/mutakt/report.tsv")
        sample.gradle("mutate", "-Pmutakt=true").build()
        assertEquals(4, report.readLines().size)

        // 비교와 숫자·Boolean 반환을 없애 변이 대상이 0개가 됨.
        File(dir, "src/main/kotlin/Age.kt").delete()
        File(dir, "src/test/kotlin/AgeTest.kt").delete()
        sample.source("src/main/kotlin/Add.kt", "fun add(a: Int, b: Int) = a.toString() + b.toString()")
        val output = sample.gradle("mutate", "-Pmutakt=true").build().output

        assertTrue("no mutation points found" in output, output)
        assertEquals(emptyList<String>(), report.readLines())
    }

    @Test
    fun `mutants of deleted sources are not judged after a plain build`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        // Age.kt를 쓰지 않아 지운 뒤에도 돎. 옛 목록이 남아 있으면 그 변이체를 켜도 통과해 모두 놓친 것으로 나옴.
        sample.source(
            "src/test/kotlin/MathTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Test

            class MathTest {
                @Test fun add() = assertEquals(3, 1 + 2)
            }
            """,
        )
        sample.gradle("compileMutaktKotlin", "-Pmutakt=true").build()
        sample.gradle("compileKotlin").build()

        // `main` 소스가 하나도 없으면 컴파일이 생략되어 목록을 새로 쓰지 않음.
        File(dir, "src/main/kotlin/Age.kt").delete()
        val output = sample.gradle("mutate", "-Pmutakt=true").build().output

        assertTrue("no mutation points found" in output, output)
        assertEquals(emptyList<String>(), File(dir, "build/mutakt/report.tsv").readLines())
    }

    @Test
    fun `a run that stops part way leaves no report that looks complete`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        // 테스트 JVM → 감독 JVM → 러너 JVM 순서임. 두 번째 변이체(:#1)를 돌릴 때 러너를 끝내 도중에 멈춘 실행을 흉내 냄.
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class AgeTest {
                @Test fun adult() {
                    if (System.getProperty("mutakt.mutant") == ":#1") {
                        ProcessHandle.current().parent().flatMap { it.parent() }.ifPresent { it.destroyForcibly() }
                        Thread.sleep(10_000)
                    }
                    assertTrue(isAdult(30))
                }
            }
            """,
        )
        // 러너를 강제로 끝내면 그 실행의 임시 디렉터리가 남음. 러너는 그 디렉터리를 `test` 태스크의 `java.io.tmpdir`
        // 아래에 만들어서, 시스템 임시 디렉터리에 쌓이지 않게 그 값을 프로젝트 안으로 정함.
        File(dir, "build.gradle.kts").appendText(
            "\ntasks.test { systemProperty(\"java.io.tmpdir\", file(\"build/test-tmp\").path) }\n",
        )

        val output = sample.gradle("mutate", "-Pmutakt=true").buildAndFail().output

        assertTrue("mutakt runner failed" in output, output)
        assertFalse(File(dir, "build/mutakt/report.tsv").exists())
        // 그때까지 내린 판정은 작업 파일에 남아 원인을 찾을 때 볼 수 있음.
        assertEquals(1, File(dir, "build/tmp/mutate/report.tsv").readLines().size)
    }

    @Test
    fun `a module without main sources finishes normally`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source(
            "src/test/kotlin/MathTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Test

            class MathTest {
                @Test fun add() = assertEquals(3, 1 + 2)
            }
            """,
        )

        val output = sample.gradle("mutate", "-Pmutakt=true").build().output

        assertTrue("no mutation points found" in output, output)
    }

    @ParameterizedTest
    @ValueSource(strings = ["5.14.4", "6.1.3"])
    fun `tests failing without mutants show which test failed and why`(junit: String, @TempDir dir: File) {
        // 이름·메시지에 한글을, 메시지에는 MS949(한국어 Windows의 플랫폼 인코딩)에 없는 글자도 넣음.
        // 플랫폼 인코딩을 거치면 깨지거나 `?`가 됨. 경로는 러너의 명령줄을 거쳐서 플랫폼 인코딩에 있는 글자로 고름.
        val project = File(dir, nonAsciiName()).apply { mkdirs() }
        val sample = SampleProject(project, junit)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Test

            class AgeTest {
                @Test fun `한글 이름`() = assertEquals("가나다", "라마바 é 😀")
            }
            """,
        )

        val output = sample.gradle("mutate", "-Pmutakt=true").buildAndFail().output

        val failure = "expected: <가나다> but was: <라마바 é 😀>"
        val log = File(project, "build/tmp/mutate/baseline.log")
        // Gradle의 출력에는 Gradle의 인코딩에 있는 글자만 보임. 로그에는 모두 남음.
        assertTrue(shownByGradle("한글 이름") in output && shownByGradle(failure) in output && log.canonicalPath in output, output)
        assertTrue(failure in log.readText(), log.readText())
    }

    @Test
    fun `a test that exits the JVM is not mistaken for a module without mutants`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Test

            class AgeTest {
                @Test fun exits() { System.exit(0) }
            }
            """,
        )

        val output = sample.gradle("mutate", "-Pmutakt=true").buildAndFail().output

        assertFalse("no mutation points found" in output, output)
        assertTrue("System.exit" in output, output)
    }

    @Test
    fun `classes recompiled without mutants during the run do not change the verdicts`(@TempDir dir: File) {
        // 다른 빌드나 테스트가 띄운 중첩 Gradle 빌드(@QuarkusTest 등)가 하는 일과 같음. 테스트는 실행 전에 떠 둔 복사본을
        // 읽으므로 판정이 그대로임. 원본을 읽었다면 변이체가 모두 살아남음.
        val sample = overwritingProject(dir, target = "File(\"build/classes/kotlin/mutakt\")")

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED", "KILLED", "KILLED"), File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] })
        assertEquals(File(dir, "plain/AgeKt.class").readBytes().toList(),
            File(dir, "build/classes/kotlin/mutakt/AgeKt.class").readBytes().toList(), "the test did not overwrite the live classes")
    }

    @Test
    fun `classes changed in the classpath copy during the run stop judging`(@TempDir dir: File) {
        // 테스트가 읽고 있는 복사본 자체를 덮어씀. 복사본이 바뀌면 그 뒤의 판정을 믿을 수 없어 멈춰야 함.
        val sample = overwritingProject(dir, target = "File(Class.forName(\"AgeKt\").protectionDomain.codeSource.location.toURI())")

        val output = sample.gradle("mutate", "-Pmutakt=true").buildAndFail().output

        assertTrue("classes the tests load changed during the run" in output && "AgeKt.class" in output, output)
    }

    /**
     * 첫 변이체(:#0, NegateComparison) 실행 중에 [target] 디렉터리를 변이 없이 컴파일한 클래스(`plain`)로 덮어쓰는 프로젝트.
     * 이 변이체는 첫 assert에서 실패해서 덮어쓰기를 맨 앞에 둠. 기준 실행 중에 덮어쓰면 기준 실행 뒤의 확인만 시험됨.
     */
    private fun overwritingProject(dir: File, target: String): SampleProject {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertFalse
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            import java.io.File

            class AgeTest {
                @Test fun adult() {
                    if (System.getProperty("mutakt.mutant") == ":#0") {
                        File("plain").copyRecursively($target, overwrite = true)
                    }
                    assertTrue(isAdult(30))
                    assertFalse(isAdult(10))
                }
            }
            """,
        )
        sample.gradle("compileKotlin").build()
        File(dir, "build/classes/kotlin/main").copyRecursively(File(dir, "plain"))
        return sample
    }

    @Test
    fun `prints the number of mutants first and the progress while judging`(@TempDir dir: File) {
        val sample = SampleProject(dir)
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

        val output = sample.gradle("mutate", "-Pmutakt=true").build().output
        val quiet = sample.gradle("mutate", "--rerun", "-Pmutakt=true", "-q").build().output

        // 변이체 수는 판정 전에, 판정한 수는 요약보다 먼저 하나씩 찍음.
        val positions = listOf(
            "judging 4 mutants", "judged 1 of 4 mutants", "judged 2 of 4 mutants",
            "judged 3 of 4 mutants", "judged 4 of 4 mutants", "4 mutants, 2 survived, score 50%",
        ).map { output.indexOf("mutakt: $it") }
        assertTrue(positions.first() >= 0 && positions == positions.sorted(), output)
        // 진행 줄도 요약처럼 `-q`에서는 보이지 않음.
        assertFalse("mutakt: judged" in quiet, quiet)
    }

    @Test
    fun `a single mutant is counted in the singular`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        // Unit 함수 안의 `==` 하나는 변이체를 하나만 만듦.
        sample.source("src/main/kotlin/Zero.kt", "fun isZero(x: Int) { require(x == 0) }")
        val notJudged = sample.gradle("mutate", "-Pmutakt=true").build().output
        sample.source(
            "src/test/kotlin/ZeroTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class ZeroTest {
                @Test fun zero() { isZero(0) }
            }
            """,
        )
        val judged = sample.gradle("mutate", "-Pmutakt=true").build().output

        assertTrue("mutakt: no test classes found, so 1 mutant is not judged" in notJudged.lines(), notJudged)
        val lines = listOf(
            "mutakt: judging 1 mutant; initial baseline and mutant runs are followed by failure verification and timeout retries",
            "mutakt: judged 1 of 1 mutant",
            "mutakt: 1 mutant, 0 survived, score 100%",
        )
        assertTrue(judged.lines().containsAll(lines), judged)
    }

    @Test
    fun `the time limit floor for mutakt's own tests reaches the runner`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        // 설정이 러너까지 가지 않으면 제한이 기준 실행의 3배에 5초라 약 8~14초이고, 30초를 자는 :#1이 TIMED_OUT이 됨.
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class AgeTest {
                @Test fun adult() {
                    if (System.getProperty("mutakt.mutant") == ":#1") Thread.sleep(30_000)
                    assertTrue(isAdult(30))
                }
            }
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(
            listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"),
            File(dir, "build/mutakt/report.tsv").readLines().map { it.split('	')[4] },
        )
    }

    @Test
    fun `an invalid time limit floor fails with a message`(@TempDir dir: File) {
        val sample = SampleProject(dir, timeoutFloorMillis = null)

        val output = sample.gradle("mutate", "-Pmutakt=true", "-Pmutakt.internal.timeoutFloorMillis=soon").buildAndFail().output

        assertTrue("must be a whole number of milliseconds" in output, output)
    }

    @Test
    fun `the summary shows which mutants timed out`(@TempDir dir: File) {
        val sample = SampleProject(dir, timeoutFloorMillis = TIMEOUT_TEST_FLOOR_MILLIS)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        // 경계 변이체(:#1)를 켜면 끝나지 않아 두 배의 제한으로 다시 돌려도 시간을 넘김.
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class AgeTest {
                @Test fun adult() {
                    if (System.getProperty("mutakt.mutant") == ":#1") java.util.concurrent.CountDownLatch(1).await()
                    assertTrue(isAdult(30))
                }
            }
            """,
        )

        val output = sample.gradle("mutate", "-Pmutakt=true").build().output

        assertTrue("mutakt: 4 mutants, 1 survived, 1 timed out (counted as killed), score 75%" in output, output)
        assertTrue("  timed out  src/main/kotlin/Age.kt:1:29  ConditionalBoundary" in output, output)
    }

    @Test
    fun `a busy machine slows the runs without mutants too, so a surviving mutant is not timed out`(@TempDir dir: File) {
        val sample = SampleProject(dir, timeoutFloorMillis = BUSY_TEST_FLOOR_MILLIS)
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
        // 모든 시간이 같은 실행에서 잰 제한 L에 비례함: 첫 실행은 L에서, 그 뒤 대조 실행은 2L에서 끊김.
        // 반복 실행은 (몇 번째 라운드든) 그 대조 실행이 쓴 시간(2L)의 1.5배인 3L을 자고 끝남. 제한은 최소 12L이라 반복이 시간을 넘길 수 없고,
        // 결과로 판정하면 SURVIVED. 제한이 2L로 고정된 규칙에서는 두 라운드 모두 확정되어 TIMED_OUT이 됨.
        sample.source(
            "src/test/kotlin/BusyTest.kt",
            """
            import org.junit.jupiter.api.Test
            import java.io.File
            import java.util.concurrent.CountDownLatch

            class BusyTest {
                @Test fun busy() {
                    val mutant = System.getProperty("mutakt.mutant").orEmpty()
                    val log = File("busy-runs.txt")
                    val previous = if (log.exists()) log.readLines() else emptyList()
                    java.io.FileWriter(log, true).use { it.appendLine(mutant + ";" + System.currentTimeMillis()) }
                    val ones = previous.count { it.startsWith(":#1;") }
                    when {
                        previous.isEmpty() -> Unit
                        mutant == ":#1" && ones == 0 -> CountDownLatch(1).await()
                        mutant.isEmpty() && ones == 1 && previous.last().startsWith(":#1;") -> CountDownLatch(1).await()
                        mutant == ":#1" && ones >= 1 -> {
                            val first = previous.indexOfFirst { it.startsWith(":#1;") }
                            val (hung, retried) = previous.subList(first + 1, first + 3).map { it.substringAfter(';').toLong() }
                            Thread.sleep((retried - hung) * 3 / 2)
                        }
                    }
                }
            }
            """,
        )

        val output = sample.gradle("mutate", "-Pmutakt=true").build().output

        val statuses = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('	')[4] }
        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), statuses, output)
        assertTrue("did not finish within" in output, output)
        assertFalse("timed out (counted as killed)" in output, output)
    }

    @Test
    fun `the score is printed again when nothing changed, but not after a failed run`(@TempDir dir: File) {
        val sample = SampleProject(dir)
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

        val same = sample.gradle("mutate", "-Pmutakt=true").build()
        val failed = sample.gradle("mutate").buildAndFail().output

        // 변이체를 다시 돌리지 않고 지난 결과에서 점수를 읽음.
        assertEquals(TaskOutcome.UP_TO_DATE, same.task(":mutate")?.outcome, same.output)
        assertTrue("mutakt: 4 mutants, 2 survived, score 50%" in same.output, same.output)
        assertTrue("survived  src/main/kotlin/Age.kt:1:29  ConditionalBoundary" in same.output, same.output)
        // 지난 결과 파일은 남아 있지만 그 점수를 실패한 이번 실행의 결과처럼 찍지 않음.
        assertFalse("score 50%" in failed, failed)
    }

    @Test
    fun `a skipped mutate does not print the score of an earlier run`(@TempDir dir: File) {
        val sample = SampleProject(dir)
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
        sample.gradle("mutate", "-Pmutakt=true", "--configuration-cache").build()
        // 저장한 구성을 다시 쓰는 빌드도 UP-TO-DATE인 `mutate`의 점수는 다시 찍음.
        val same = sample.gradle("mutate", "-Pmutakt=true", "--configuration-cache").build().output
        assertTrue("Reusing configuration cache" in same && "score 50%" in same, same)

        // 건너뛰는 동안 경계값을 확인하는 테스트가 생김. 남은 결과 파일의 50%는 지금 코드의 점수가 아님.
        sample.source(
            "src/test/kotlin/AgeEdgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class AgeEdgeTest {
                @Test fun edge() { assertTrue(isAdult(18)); assertTrue(!isAdult(17)) }
            }
            """,
        )
        val buildFile = File(dir, "build.gradle.kts")
        val script = buildFile.readText()
        for (skip in listOf("enabled = false", "onlyIf { false }")) {
            buildFile.writeText("$script\ntasks.named(\"mutate\") { $skip }\n")
            val skipped = sample.gradle("mutate", "-Pmutakt=true", "--configuration-cache").build()
            assertEquals(TaskOutcome.SKIPPED, skipped.task(":mutate")?.outcome, skipped.output)
            assertFalse("score" in skipped.output, skipped.output)
        }

        // 다시 켜면 지금 코드로 판정한 점수를 찍음. `--rerun-tasks`는 UP-TO-DATE인지 묻지 않고 태스크를 돌림.
        buildFile.writeText(script)
        val rerun = sample.gradle("mutate", "-Pmutakt=true", "--configuration-cache", "--rerun-tasks").build().output
        assertTrue("score 100%" in rerun, rerun)
    }

    @Test
    fun `refuses to run on code compiled without mutants`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")

        val output = sample.gradle("mutate").buildAndFail().output

        assertTrue("-Pmutakt=true" in output, output)
    }

    @Test
    fun `failureRepeats reaches the runner, is recorded and is an input`(@TempDir dir: File) {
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
        val script = File(dir, "build.gradle.kts")
        script.appendText("\nmutakt { failureRepeats.set(2) }\n")

        sample.gradle("mutate", "-Pmutakt=true").build()

        // 1 + M + K x (n + 2) with M = 4 mutants, K = 2 mutants that fail first and n = 2.
        assertEquals(13, File(dir, "hook-ran.txt").readLines().size)
        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), File(dir, "build/mutakt/report.tsv").readLines().map { it.split('	')[4] })
        val metadata = File(dir, "build/mutakt/run-metadata.tsv").readLines().drop(1).associate { it.substringBefore('	') to it.substringAfter('	') }
        assertEquals("2", metadata["failure_repeats"])

        val same = sample.gradle("mutate", "-Pmutakt=true").build()
        assertEquals(TaskOutcome.UP_TO_DATE, same.task(":mutate")?.outcome)

        script.writeText(script.readText().replace("failureRepeats.set(2)", "failureRepeats.set(3)"))
        val changed = sample.gradle("mutate", "-Pmutakt=true").build()
        assertEquals(TaskOutcome.SUCCESS, changed.task(":mutate")?.outcome)

        script.writeText(script.readText().replace("failureRepeats.set(3)", "failureRepeats.set(0)"))
        val output = sample.gradle("mutate", "-Pmutakt=true").buildAndFail().output
        assertTrue("between 1 and 5" in output, output)
    }
}
