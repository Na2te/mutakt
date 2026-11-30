package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.util.concurrent.TimeUnit

class FailureIdentityTest {
    private fun sample(dir: File, execution: String, settings: String = ""): SampleProject {
        val sample = SampleProject(dir, published = true)
        File(dir, "build.gradle.kts").appendText("\nmutakt { testExecution.set(\"$execution\"); $settings }\n")
        sample.source("src/main/kotlin/A.kt", "fun number(n: Int): Int = n")
        return sample
    }

    private fun report(dir: File) = File(dir, "build/mutakt/report.tsv").readLines().single().split('\t')

    @ParameterizedTest
    @ValueSource(strings = ["gradle", "junit"])
    fun `a display name that changes between runs does not make a kill unstable`(execution: String, @TempDir dir: File) {
        val sample = sample(dir, execution)
        sample.source("src/test/kotlin/ATest.kt", """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.DynamicTest
            import org.junit.jupiter.api.TestFactory
            import org.junit.jupiter.params.ParameterizedTest
            import org.junit.jupiter.params.provider.MethodSource
            class Label { override fun toString() = "volatile-" + java.util.UUID.randomUUID() }
            class ATest {
                @ParameterizedTest @MethodSource("labels")
                fun each(label: Label) = assertEquals(2, number(2))
                @TestFactory
                fun dynamic() = listOf(DynamicTest.dynamicTest("volatile-" + java.util.UUID.randomUUID()) { assertEquals(3, number(3)) })
                companion object { @JvmStatic fun labels() = listOf(Label()) }
            }
        """)
        sample.gradle("mutate", "-Pmutakt=true").build()
        val row = report(dir)
        assertEquals("KILLED", row[4], row.toString())
        assertEquals(2, row.size - 6, row.toString())
        assertTrue(row.none { "volatile-" in it }, row.toString())
    }

    @ParameterizedTest
    @ValueSource(strings = ["gradle", "junit"])
    fun `a different invocation failing in the repeat is still unstable`(execution: String, @TempDir dir: File) {
        val sample = sample(dir, execution)
        val turns = File(dir, "turns.txt").absolutePath.replace('\\', '/')
        // 변이체가 켜진 JVM마다 실패하는 호출이 [1]과 [2]를 번갈아 바뀜.
        sample.source("src/test/kotlin/ATest.kt", """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.params.ParameterizedTest
            import org.junit.jupiter.params.provider.ValueSource
            import java.io.File
            class ATest {
                @ParameterizedTest @ValueSource(ints = [0, 1])
                fun each(invocation: Int) { if (invocation == turn) assertEquals(2, number(2)) }
                companion object {
                    val turn = if (number(2) == 2) -1 else {
                        val file = File("$turns")
                        val seen = if (file.exists()) file.readText().trim().toInt() else 0
                        file.writeText((seen + 1).toString())
                        seen % 2
                    }
                }
            }
        """)
        sample.gradle("mutate", "-Pmutakt=true").build()
        val row = report(dir)
        assertEquals("UNSTABLE", row[4], row.toString())
        assertTrue(row.any { "the isolated repeat did not reproduce the same test failures" in it }, row.toString())
    }

    /**
     * 같은 클래스의 같은 테스트를 두 Suite가 다른 설정으로 부름. 변이체가 켜진 JVM마다 실패하는 Suite가 번갈아 바뀜
     * ([alternate]가 거짓이면 늘 AlphaSuite). Gradle 실행 방식은 `클래스#이름`만 적어 서로 다른 실패를 같다고 봤음.
     */
    @ParameterizedTest
    @CsvSource("gradle,true", "junit,true", "gradle,false")
    fun `the same test under different suites is a different failure`(execution: String, alternate: Boolean, @TempDir dir: File) {
        val sample = sample(dir, execution)
        File(dir, "build.gradle.kts").appendText("""

            dependencies { testImplementation("org.junit.platform:junit-platform-suite") }
            tasks.test { include("**/*Suite.class") }
        """.trimIndent())
        val turns = File(dir, "turns.txt").absolutePath.replace('\\', '/')
        val choice = if (alternate) "if (seen % 2 == 0) \"Alpha\" else \"Beta\"" else "\"Alpha\""
        sample.source("src/test/kotlin/Suites.kt", """
            import org.junit.platform.suite.api.ConfigurationParameter
            import org.junit.platform.suite.api.SelectClasses
            import org.junit.platform.suite.api.Suite
            @Suite @SelectClasses(SharedTest::class) @ConfigurationParameter(key = "database", value = "Alpha") class AlphaSuite
            @Suite @SelectClasses(SharedTest::class) @ConfigurationParameter(key = "database", value = "Beta") class BetaSuite
        """)
        sample.source("src/test/kotlin/SharedTest.kt", """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.DynamicTest
            import org.junit.jupiter.api.TestFactory
            import org.junit.jupiter.api.extension.ExtendWith
            import org.junit.jupiter.api.extension.ExtensionContext
            import org.junit.jupiter.api.extension.ParameterContext
            import org.junit.jupiter.api.extension.ParameterResolver
            import java.io.File
            class Database : ParameterResolver {
                override fun supportsParameter(p: ParameterContext, e: ExtensionContext) = p.parameter.type == String::class.java
                override fun resolveParameter(p: ParameterContext, e: ExtensionContext): Any = e.getConfigurationParameter("database").get()
            }
            @ExtendWith(Database::class)
            class SharedTest {
                @TestFactory
                fun identity(database: String) = DynamicTest.dynamicTest("round trip on " + database) {
                    if (database == target) assertEquals(2, number(2))
                }
                companion object {
                    val target = if (number(2) == 2) "" else {
                        val file = File("$turns")
                        val seen = if (file.exists()) file.readText().trim().toInt() else 0
                        file.writeText((seen + 1).toString())
                        $choice
                    }
                }
            }
        """)
        sample.gradle("mutate", "-Pmutakt=true").build()
        val row = report(dir)
        assertEquals(if (alternate) "UNSTABLE" else "KILLED", row[4], row.toString())
        if (!alternate) assertTrue(row.drop(6).single().contains("AlphaSuite"), row.toString())
    }

    /** Kotest의 두 문맥 아래 같은 이름의 테스트. Gradle은 둘 다 `Models#round trip`으로 알림. */
    @Test
    fun `the same Kotest name under different contexts is a different failure`(@TempDir dir: File) {
        val sample = sample(dir, "gradle")
        File(dir, "build.gradle.kts").appendText("\ndependencies { testImplementation(\"io.kotest:kotest-runner-junit5:6.0.7\") }\n")
        val turns = File(dir, "turns.txt").absolutePath.replace('\\', '/')
        sample.source("src/test/kotlin/Models.kt", """
            import io.kotest.core.spec.style.FunSpec
            import java.io.File
            val target = if (number(2) == 2) "" else {
                val file = File("$turns")
                val seen = if (file.exists()) file.readText().trim().toInt() else 0
                file.writeText((seen + 1).toString())
                if (seen % 2 == 0) "Alpha" else "Beta"
            }
            class Models : FunSpec({
                for (name in listOf("Alpha", "Beta")) context(name) { test("round trip") { if (name == target) check(number(2) == 2) } }
            })
        """)
        sample.gradle("mutate", "-Pmutakt=true").build()
        val row = report(dir)
        assertEquals("UNSTABLE", row[4], row.toString())
    }

    @Test
    fun `a Gradle failure sharing an ID with a pass or skip has no stable identity`(@TempDir dir: File) {
        val sample = sample(dir, "gradle")
        File(dir, "build.gradle.kts").appendText("""

            dependencies { testImplementation("junit:junit:4.13.2") }
            tasks.test { useJUnit() }
        """.trimIndent())
        sample.source("src/test/java/DuplicateTest.java", """
            import org.junit.runner.*;
            import org.junit.runner.notification.*;

            @RunWith(DuplicateTest.Duplicates.class)
            public class DuplicateTest {
                public static class Duplicates extends Runner {
                    private final Description suite = Description.createSuiteDescription(DuplicateTest.class);
                    public Duplicates(Class<?> type) {
                        for (String name : new String[] { "withPass", "withSkip", "bothFail" }) {
                            for (int i = 0; i < 2; i++) {
                                suite.addChild(Description.createTestDescription(type.getName(), name, name + i));
                            }
                        }
                    }
                    public Description getDescription() { return suite; }
                    public void run(RunNotifier notifier) {
                        int i = 0;
                        for (Description row : suite.getChildren()) {
                            if (i == 3) {
                                notifier.fireTestIgnored(row);
                            } else {
                                notifier.fireTestStarted(row);
                                if (i != 0 && AKt.number(2) != 2) {
                                    notifier.fireTestFailure(new Failure(row, new AssertionError("mutated")));
                                }
                                notifier.fireTestFinished(row);
                            }
                            i++;
                        }
                    }
                }
            }
        """)
        sample.gradle("mutate", "-Pmutakt=true").build()
        val row = report(dir)
        assertEquals("UNSTABLE", row[4])
        val ids = row.drop(6).filterNot { it.startsWith("verification:") }
        assertEquals(setOf("no stable identity: DuplicateTest#withPass", "no stable identity: DuplicateTest#withSkip",
            "DuplicateTest#bothFail"), ids.toSet())
        assertEquals(3, ids.size)
    }

    @Test
    fun `Gradle execution records 10000 running tests without a new file per test`(@TempDir dir: File) {
        val sample = sample(dir, "gradle")
        // 변이체가 살아남아 테스트는 기준 실행과 변이 실행, 두 번만 돎.
        sample.source("src/test/kotlin/ATest.kt", """
            import org.junit.jupiter.api.DynamicTest
            import org.junit.jupiter.api.TestFactory
            class ATest {
                @TestFactory
                fun many() = (1..10_000).map { DynamicTest.dynamicTest("n" + it) {} }
            }
        """)
        sample.gradle("testClasses", "-Pmutakt=true").build()
        val start = System.nanoTime()
        sample.gradle("mutate", "-Pmutakt=true").build()
        val seconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start)
        println("mutate with 10000 dynamic tests in Gradle execution: $seconds s")
        assertEquals("SURVIVED", report(dir)[4])
        // 테스트마다 파일을 새로 쓰고 이름을 바꾸던 때는 백신이 있는 Windows에서 실행마다 1분 넘게 더 걸렸음.
        assertTrue(seconds < 150, "mutate took $seconds s")
    }
}
