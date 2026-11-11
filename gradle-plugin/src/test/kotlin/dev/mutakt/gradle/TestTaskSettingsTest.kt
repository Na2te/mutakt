package dev.mutakt.gradle

import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File

/** 테스트 JVM이 `test` 태스크와 같은 환경에서 도는지 봄. 환경이 다르면 평소와 다른 결과로 판정하게 됨. */
class TestTaskSettingsTest {
    private val assertTests =
        """
        import org.junit.jupiter.api.Test

        class AgeTest {
            @Test fun edge() { assert(isAdult(18)); assert(!isAdult(17)) }
        }
        """

    @Test
    fun `assert statements check the code as they do under the test task`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("src/test/kotlin/AgeTest.kt", assertTests)

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "KILLED"), statuses(dir))
    }

    @Test
    fun `assertions stay off when the test task turns them off`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText("\ntasks.test { enableAssertions = false }\n")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("src/test/kotlin/AgeTest.kt", assertTests)

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("SURVIVED", "SURVIVED"), statuses(dir))
    }

    @Test
    fun `system properties, JVM arguments, environment and working directory reach the tests`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText(
            """

            tasks.test {
                systemProperty("mode", "x")
                jvmArgs("-Dspaced=a b \"q\"", "@jvm.args")
                environment("MODE_ENV", "y")
                workingDir = file("work")
            }
            """.trimIndent(),
        )
        // 상대 경로의 인자 파일은 `test`에서처럼 작업 디렉터리에서 찾음.
        sample.source("work/jvm.args", "-Dfrom.file=z")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/SettingsTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            import java.io.File

            class SettingsTest {
                @Test fun property() = assertEquals("x", System.getProperty("mode"))
                @Test fun jvmArgument() = assertEquals("a b \"q\"", System.getProperty("spaced"))
                @Test fun argumentFile() = assertEquals("z", System.getProperty("from.file"))
                @Test fun environment() = assertEquals("y", System.getenv("MODE_ENV"))
                @Test fun workingDirectory() = assertEquals("work", File("").absoluteFile.name)
                @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED"), statuses(dir))
    }

    @Test
    fun `without a heap size on the test task, tests get Gradle's default of 512 MB`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        // JVM 기본 힙은 컴퓨터의 메모리에 따라 달라 인자로 확인함.
        sample.source(
            "src/test/kotlin/HeapTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            import java.lang.management.ManagementFactory

            class HeapTest {
                private val heapArgs = ManagementFactory.getRuntimeMXBean().inputArguments.filter { it.startsWith("-Xmx") }
                @Test fun heap() = assertEquals(listOf("-Xmx512m"), heapArgs)
                @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED"), statuses(dir))
    }

    @ParameterizedTest
    @ValueSource(strings = ["forkEvery = 1", "maxParallelForks = 3"])
    fun `without a heap size, tests get the JVM's default if the test task splits classes`(split: String, @TempDir dir: File) {
        val sample = SampleProject(dir)
        // 512MB는 클래스 일부만 도는 `test`의 JVM 하나에 맞춘 한도임. `mutate`는 모든 클래스를 JVM 하나에서 돌림.
        File(dir, "build.gradle.kts").appendText("\ntasks.test { $split }\n")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/HeapTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            import java.lang.management.ManagementFactory

            class HeapTest {
                private val heapArgs = ManagementFactory.getRuntimeMXBean().inputArguments.filter { it.startsWith("-Xmx") }
                @Test fun heap() = assertEquals(emptyList<String>(), heapArgs)
                @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED"), statuses(dir))
    }

    @Test
    fun `huge methods are JIT-compiled under test as under mutate, with the option given once`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        // `MUTAKT_MUTANT`로 `test`를 돌려 본 판정이 `mutate`와 같으려면 두 JVM의 옵션이 같아야 함.
        // Gradle 9의 `test`는 Launcher를 선언해야 돎.
        File(dir, "build.gradle.kts").appendText("\ndependencies { testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\") }\n")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/JitTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            import java.lang.management.ManagementFactory

            class JitTest {
                private val jitArgs = ManagementFactory.getRuntimeMXBean().inputArguments.filter { "DontCompileHugeMethods" in it }
                @Test fun jit() = assertEquals(listOf("-XX:-DontCompileHugeMethods"), jitArgs)
                @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )

        sample.gradle("test", "mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED"), statuses(dir))
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `huge methods stay interpreted when the JVM arguments of the test task say so`(argumentFile: Boolean, @TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "jit.args").writeText("-XX:+DontCompileHugeMethods")
        val option = if (argumentFile) "@jit.args" else "-XX:+DontCompileHugeMethods"
        // 사용자가 준 옵션은 mutakt가 넣은 옵션 뒤에 놓여 이김.
        File(dir, "build.gradle.kts").appendText(
            """

            dependencies { testRuntimeOnly("org.junit.platform:junit-platform-launcher") }
            tasks.test { jvmArgs = listOf("$option") }
            """.trimIndent(),
        )
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/JitTest.kt",
            """
            import com.sun.management.HotSpotDiagnosticMXBean
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            import java.lang.management.ManagementFactory

            class JitTest {
                private val hotspot = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean::class.java)
                @Test fun jit() = assertEquals("true", hotspot.getVMOption("DontCompileHugeMethods").value)
                @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )

        sample.gradle("test", "mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED"), statuses(dir))
    }

    @ParameterizedTest
    @ValueSource(strings = ["5.14.4", "6.1.3"])
    fun `tests excluded by tag stay out as they do under the test task`(junit: String, @TempDir dir: File) {
        val sample = SampleProject(dir, junit)
        File(dir, "build.gradle.kts").appendText("\ntasks.test { useJUnitPlatform { excludeTags(\"slow\") } }\n")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Assertions.fail
            import org.junit.jupiter.api.Tag
            import org.junit.jupiter.api.Test

            class AgeTest {
                @Tag("slow") @Test fun excluded() { fail<Unit>("excluded by the test task") }
                @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED"), statuses(dir))
    }

    @Test
    fun `test classes excluded by pattern stay out, and nested tests still run`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        // 패턴은 `AgeIT$Edge.class`에 맞지 않음. `test`는 @Nested 클래스를 바깥 클래스를 통해서만 돌려 함께 빠짐.
        File(dir, "build.gradle.kts").appendText("\ntasks.test { exclude(\"**/*IT.class\") }\n")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeIT.kt",
            """
            import org.junit.jupiter.api.Assertions.fail
            import org.junit.jupiter.api.Nested
            import org.junit.jupiter.api.Test

            class AgeIT {
                @Test fun excluded() { fail<Unit>("excluded by the test task") }
                @Nested inner class Edge {
                    @Test fun excluded() { fail<Unit>("excluded by the test task") }
                }
            }
            """,
        )
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Nested
            import org.junit.jupiter.api.Test

            class AgeTest {
                @Nested inner class Adult {
                    @Test fun adult() = assertTrue(isAdult(30))
                }
            }
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED"), statuses(dir))
    }

    @Test
    fun `JUnit 4 classes inside an Enclosed class excluded by pattern stay out`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        // `test`는 Enclosed 안의 클래스를 바깥 클래스의 러너를 통해서만 돌림. 패턴에 맞지 않는 `AgeIT$Edge`도 함께 빠짐.
        File(dir, "build.gradle.kts").appendText(
            """

            dependencies {
                testImplementation("junit:junit:4.13.2")
                testRuntimeOnly("org.junit.vintage:junit-vintage-engine")
            }
            tasks.test { exclude("**/*IT.class") }
            """.trimIndent(),
        )
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeIT.kt",
            """
            import org.junit.Assert.fail
            import org.junit.Test
            import org.junit.experimental.runners.Enclosed
            import org.junit.runner.RunWith

            @RunWith(Enclosed::class)
            class AgeIT {
                class Edge {
                    @Test fun excluded() { fail("excluded by the test task") }
                }
            }
            """,
        )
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

        assertEquals(listOf("KILLED", "SURVIVED"), statuses(dir))
    }

    @Test
    fun `TestNG inner classes of a class excluded by pattern still run`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        // `useTestNG()`의 `test`는 안쪽 클래스도 따로 골라 돌림. 패턴에 맞지 않는 `AgeIT$Boundary`는 바깥 클래스가 빠져도 돎.
        File(dir, "build.gradle.kts").writeText(
            """
            plugins {
                kotlin("jvm")
                id("io.github.na2te.mutakt")
            }
            dependencies {
                testImplementation("org.testng:testng:7.10.2")
                testRuntimeOnly("org.junit.support:testng-engine:1.0.6")
            }
            tasks.test {
                useTestNG()
                exclude("**/*IT.class")
            }
            """.trimIndent(),
        )
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeIT.kt",
            """
            import org.testng.annotations.Test

            class AgeIT {
                @Test fun excluded() = check(false) { "excluded by the test task" }
                inner class Boundary {
                    @Test fun eighteen() = check(isAdult(18))
                }
            }
            """,
        )
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.testng.annotations.Test

            class AgeTest {
                @Test fun adult() = check(isAdult(30))
            }
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "KILLED"), statuses(dir))
    }

    @Test
    fun `with the configuration cache, the test classes compiled in that build run`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText("\ntasks.test { exclude(\"**/*IT*\") }\n")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeIT.kt",
            """
            import org.junit.jupiter.api.Assertions.fail
            import org.junit.jupiter.api.Test

            class AgeIT {
                @Test fun excluded() { fail<Unit>("excluded by the test task") }
            }
            """,
        )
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

        // 구성을 저장하는 빌드는 테스트를 컴파일하기 전에 구성을 마침.
        sample.gradle("mutate", "-Pmutakt=true", "--configuration-cache").build()
        assertEquals(listOf("KILLED", "SURVIVED"), statuses(dir))

        // 저장한 구성을 다시 쓰는 빌드에서는 새 테스트 클래스가 경계 변이체를 잡음.
        sample.source(
            "src/test/kotlin/AgeEdgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class AgeEdgeTest {
                @Test fun edge() = assertTrue(isAdult(18))
            }
            """,
        )
        val output = sample.gradle("mutate", "-Pmutakt=true", "--configuration-cache").build().output

        assertTrue("Reusing configuration cache" in output, output)
        assertEquals(listOf("KILLED", "KILLED"), statuses(dir))
    }

    @Test
    fun `test classes run in the order of the test task`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        // `test`로도 돌려 이 순서로 통과함을 보임. Gradle 9의 `test`는 Launcher를 선언해야 돎.
        File(dir, "build.gradle.kts").appendText("\ndependencies { testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\") }\n")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        // `test`는 디렉터리마다 파일을 하위 디렉터리보다 먼저 이름 순으로 돌려 LoginTest가 먼저 돎. ProfileTest는 그 뒤에만
        // 통과함. JUnit에 클래스를 찾게 하거나(해시 순) Windows가 디렉터리를 읽어 주는 순서로 돌리면 ProfileTest가 먼저 돎.
        sample.source(
            "src/test/kotlin/LoginTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class LoginTest {
                @Test fun logIn() {
                    System.setProperty("user", "kim")
                    assertTrue(isAdult(18))
                }
            }
            """,
        )
        sample.source(
            "src/test/kotlin/account/ProfileTest.kt",
            """
            package account

            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Test

            class ProfileTest {
                @Test fun user() = assertEquals("kim", System.getProperty("user"))
            }
            """,
        )

        sample.gradle("test", "mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "KILLED"), statuses(dir))
    }

    @Test
    fun `Kotest 6 specs run as they do under the test task`(@TempDir dir: File) {
        // Kotest 6.0~6.1.7은 클래스를 하나씩 받아야 테스트를 찾음. `test` 태스크는 늘 그렇게 넘김. 이 Kotest는 JUnit 5용임.
        val sample = SampleProject(dir, "5.14.4")
        File(dir, "build.gradle.kts").appendText("\ndependencies { testImplementation(\"io.kotest:kotest-runner-junit5:6.0.7\") }\n")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeSpec.kt",
            """
            import io.kotest.core.spec.style.StringSpec
            import io.kotest.matchers.shouldBe

            class AgeSpec : StringSpec({
                "adult" { isAdult(30) shouldBe true }
            })
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED"), statuses(dir))
    }

    @Test
    fun `a classpath added to the test task reaches the tests`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText("\ntasks.test { classpath += files(\"extra\") }\n")
        sample.source("extra/marker.txt", "x")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertNotNull
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class AgeTest {
                @Test fun resource() { assertNotNull(javaClass.getResource("/marker.txt")) }
                @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED"), statuses(dir))
    }

    @Test
    fun `tests that hang without mutants stop at the timeout of the test task`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        // 빌드 스크립트 안의 `java`는 java 확장을 가리켜서 `Duration`은 맨 앞에 import함. `mutate`의 시간 제한은 기준
        // 실행에 제한이 없을 때 이 테스트가 끝나지 않게 하는 안전장치임.
        val buildFile = File(dir, "build.gradle.kts")
        buildFile.writeText(
            "import java.time.Duration\n" + buildFile.readText() + "\n" +
                "tasks.test { timeout.set(Duration.ofSeconds(5)) }\n" +
                "tasks.named(\"mutate\") { timeout.set(Duration.ofSeconds(90)) }\n",
        )
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            import java.util.concurrent.CountDownLatch

            class AgeTest {
                @Test fun adult() = assertTrue(isAdult(30))
                @Test fun deadlocks() = CountDownLatch(1).await()
            }
            """,
        )

        val output = sample.gradle("mutate", "-Pmutakt=true").buildAndFail().output

        assertTrue("did not finish within 5s" in output && "baseline.log" in output, output)
    }

    @Test
    fun `the run without mutants may take the timeout of the test task times its maxParallelForks`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        // `test`는 두 클래스를 JVM 둘에서 함께 돌려 3초 남짓에 끝냄. 기준 실행은 JVM 하나에서 차례로 돌려 6초 넘게 걸림.
        val buildFile = File(dir, "build.gradle.kts")
        buildFile.writeText(
            "import java.time.Duration\n" + buildFile.readText() + "\n" +
                "tasks.test { maxParallelForks = 2; timeout.set(Duration.ofSeconds(5)) }\n",
        )
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/SlowTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class AdultTest { @Test fun adult() { Thread.sleep(3_000); assertTrue(isAdult(30)) } }
            class ChildTest { @Test fun child() { Thread.sleep(3_000); assertTrue(!isAdult(10)) } }
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED"), statuses(dir))
    }

    @Test
    fun `tests the test filter leaves out get an extended but bounded timeout`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        // `test`는 SlowTest를 걸러 내 3초 안에 끝냄. `mutate`는 필터를 따르지 못해 SlowTest도 돌림.
        val buildFile = File(dir, "build.gradle.kts")
        buildFile.writeText(
            "import java.time.Duration\n" + buildFile.readText() + "\n" +
                "tasks.test { filter { excludeTestsMatching(\"SlowTest\") }; timeout.set(Duration.ofSeconds(3)) }\n",
        )
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class AgeTest { @Test fun adult() = assertTrue(isAdult(30)) }
            class SlowTest { @Test fun slow() = Thread.sleep(4_000) }
            """,
        )

        val output = sample.gradle("mutate", "-Pmutakt=true").build().output

        assertEquals(listOf("KILLED", "SURVIVED"), statuses(dir))
        assertTrue("10 times the test timeout" in output, output)
    }

    @Test
    fun `tests come from the classes and classpath the test task points at`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        // JUnit도 이 소스 세트에만 있음. `test` 소스 세트만 보면 테스트도 JUnit도 찾지 못함.
        File(dir, "build.gradle.kts").writeText(
            """
            plugins {
                kotlin("jvm")
                id("io.github.na2te.mutakt")
            }
            val other = sourceSets.create("other") {
                compileClasspath += sourceSets["main"].output
                runtimeClasspath += sourceSets["main"].output
            }
            dependencies {
                "otherImplementation"(platform("org.junit:junit-bom:6.1.3"))
                "otherImplementation"("org.junit.jupiter:junit-jupiter")
            }
            tasks.test {
                useJUnitPlatform()
                testClassesDirs = other.output.classesDirs
                classpath = other.runtimeClasspath
            }
            """.trimIndent(),
        )
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/other/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class AgeTest {
                @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED"), statuses(dir))
    }

    @Test
    fun `tasks the test task depends on run first, but the test task and its finalizers do not`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText(
            """

            val prepare = tasks.register("prepareTest") {
                val out = layout.buildDirectory.file("prepared.txt")
                outputs.file(out)
                doLast { out.get().asFile.writeText("ok") }
            }
            val report = tasks.register("reportTest") { doLast { println("report") } }
            tasks.test {
                dependsOn(prepare)
                finalizedBy(report)
            }
            """.trimIndent(),
        )
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            import java.io.File

            class AgeTest {
                @Test fun prepared() = assertTrue(File("build/prepared.txt").exists())
                @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )

        val result = sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED"), statuses(dir))
        assertEquals(TaskOutcome.SUCCESS, result.task(":prepareTest")?.outcome)
        assertNull(result.task(":test"), result.output)
        assertNull(result.task(":reportTest"), result.output)
    }

    @Test
    fun `a test filter that is not applied is reported`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText("\ntasks.test { filter { includeTestsMatching(\"*AgeTest\") } }\n")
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

        assertTrue("test filter" in output && "*AgeTest" in output, output)
    }

    @Test
    fun `tests of a disabled test task are not run, with a warning`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText("\ntasks.test { enabled = providers.gradleProperty(\"testEnabled\").get().toBoolean() }\n")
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

        val output = sample.gradle("mutate", "-Pmutakt=true", "-PtestEnabled=false").build().output
        assertTrue("test task is disabled" in output, output)
        assertEquals(emptyList<String>(), statuses(dir))

        // 바뀐 것이 없어 UP-TO-DATE여도 다시 알림.
        val same = sample.gradle("mutate", "-Pmutakt=true", "-PtestEnabled=false").build()
        assertEquals(TaskOutcome.UP_TO_DATE, same.task(":mutate")?.outcome, same.output)
        assertTrue("test task is disabled" in same.output, same.output)

        // 다시 켜면 이전 결과를 재사용하지 않고 판정함.
        sample.gradle("mutate", "-Pmutakt=true", "-PtestEnabled=true").build()
        assertEquals(listOf("KILLED", "SURVIVED"), statuses(dir))
    }

    @Test
    fun `a forkEvery that is not applied is reported`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText("\ntasks.test { forkEvery = 1 }\n")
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

        assertTrue("forkEvery" in output, output)
    }

    @Test
    fun `tests failing without mutants point at doFirst of the test task, which is not run`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        // doFirst는 `test`가 돌 때만 실행되어 `mutate`의 테스트 JVM에는 이 프로퍼티가 없음.
        File(dir, "build.gradle.kts").appendText("\ntasks.test { doFirst { systemProperty(\"db.url\", \"x\") } }\n")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Test

            class AgeTest {
                @Test fun database() = assertEquals("x", System.getProperty("db.url"))
            }
            """,
        )

        val output = sample.gradle("mutate", "-Pmutakt=true").buildAndFail().output

        assertTrue("doFirst" in output, output)
    }

    @Test
    fun `tests running out of memory in one JVM point at maxParallelForks of the test task`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        // `test`는 두 클래스를 JVM 둘에 하나씩 돌려 JVM마다 160MB만 붙잡음. `mutate`는 둘을 256MB인 JVM 하나에서 돌려
        // 메모리가 모자람. Gradle 9의 `test`는 Launcher를 선언해야 돎.
        File(dir, "build.gradle.kts").appendText(
            """

            dependencies { testRuntimeOnly("org.junit.platform:junit-platform-launcher") }
            tasks.test {
                maxParallelForks = 2
                maxHeapSize = "256m"
            }
            """.trimIndent(),
        )
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/MemoryTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            object Retained { val arrays = mutableListOf<ByteArray>() }

            class AdultTest { @Test fun adult() { Retained.arrays += ByteArray(160 shl 20); assertTrue(isAdult(30)) } }
            class ChildTest { @Test fun child() { Retained.arrays += ByteArray(160 shl 20); assertTrue(!isAdult(10)) } }
            """,
        )

        val result = sample.gradle("test", "mutate", "-Pmutakt=true").buildAndFail()

        assertEquals(TaskOutcome.SUCCESS, result.task(":test")?.outcome, result.output)
        assertTrue("run out of memory" in result.output && "maxParallelForks" in result.output, result.output)
    }

    private fun statuses(projectDir: File) = File(projectDir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] }
}
