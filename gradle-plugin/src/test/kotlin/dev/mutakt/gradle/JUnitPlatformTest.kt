package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.io.File

/** `mutate`가 프로젝트의 JUnit Platform을 찾아 그 버전의 Launcher로 테스트를 돌리는지 봄. JUnit을 선언하는 방식은 프로젝트마다 다름. */
class JUnitPlatformTest {
    private val ageTest =
        """
        import org.junit.jupiter.api.Assertions.assertTrue
        import org.junit.jupiter.api.Test

        class AgeTest {
            @Test fun adult() = assertTrue(isAdult(30))
        }
        """

    @Test
    fun `a Jupiter engine on the test classpath works with a zip extension`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText(
            """

            dependencies { testRuntimeOnly("org.junit.platform:junit-platform-launcher") }
            val archive = tasks.register<Copy>("renameEngine") {
                from(configurations.testRuntimeClasspath)
                include("junit-jupiter-engine-*.jar")
                rename { "engine.zip" }
                into(layout.buildDirectory.dir("engine"))
            }
            tasks.test {
                classpath = classpath.filter { !it.name.startsWith("junit-jupiter-engine-") } +
                    files(archive.map { it.destinationDir.resolve("engine.zip") })
            }
            mutakt { testExecution.set("junit") }
            """.trimIndent(),
        )
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("src/test/kotlin/AgeTest.kt", ageTest)

        sample.gradle("test").build()
        assertTrue(File(dir, "build/test-results/test/TEST-AgeTest.xml").isFile)
        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), statuses(dir))
    }

    @Test
    fun `a service descriptor containing only comments still needs an engine`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText(
            """

            dependencies { testRuntimeOnly("org.junit.platform:junit-platform-launcher") }
            configurations.testRuntimeClasspath { exclude(group = "org.junit.jupiter", module = "junit-jupiter-engine") }
            """.trimIndent(),
        )
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("src/test/kotlin/AgeTest.kt", ageTest)
        sample.source("src/test/resources/$TEST_ENGINE_SERVICE", "# no providers\n\n  # reserved")

        val output = sample.gradle("mutate", "-Pmutakt=true").buildAndFail().output

        assertTrue("no JUnit Platform test engine on the test runtime classpath" in output, output)
        assertTrue("junit-jupiter:" in output, output)
    }

    @Test
    fun `a launcher pinned below the engine is used as pinned`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        // Launcher만 엔진(6.1.3)보다 낮은 버전으로 고정함.
        File(dir, "build.gradle.kts").appendText(
            "\ndependencies { testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\") { version { strictly(\"6.0.3\") } } }\n",
        )
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("src/test/kotlin/AgeTest.kt", ageTest)

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), statuses(dir))
    }

    @ParameterizedTest
    @CsvSource("6.1.3, 5.14.4", "5.14.4, 6.1.3")
    fun `the launcher follows the test task classpath instead of the default source set`(
        defaultJUnit: String,
        actualJUnit: String,
        @TempDir dir: File,
    ) {
        val sample = SampleProject(dir, defaultJUnit)
        val buildFile = File(dir, "build.gradle.kts")
        buildFile.appendText(
            """

            val other = sourceSets.create("other") {
                compileClasspath += sourceSets["main"].output
                runtimeClasspath += sourceSets["main"].output
            }
            dependencies {
                "otherImplementation"(platform("org.junit:junit-bom:$actualJUnit"))
                "otherImplementation"("org.junit.jupiter:junit-jupiter")
                "otherRuntimeOnly"("org.junit.platform:junit-platform-launcher")
            }
            tasks.test {
                testClassesDirs = other.output.classesDirs
                classpath = other.runtimeClasspath
            }
            """.trimIndent(),
        )
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("src/other/kotlin/AgeTest.kt", ageTest)

        // 사용자가 Launcher를 선언한 경우 일반 테스트와 변이 테스트 모두 실제 소스 세트의 JUnit으로 돎.
        sample.gradle("test").build()
        sample.gradle("mutate", "-Pmutakt=true").build()
        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), statuses(dir))

        // 선언을 빼도 mutakt가 같은 소스 세트의 엔진 버전에 맞는 Launcher를 붙여야 함.
        buildFile.writeText(buildFile.readLines().filterNot { "otherRuntimeOnly" in it }.joinToString("\n"))
        sample.gradle("mutate", "-Pmutakt=true").build()
        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), statuses(dir))
    }

    @Test
    fun `a JUnit that cannot be resolved is reported in Gradle's words, not as missing`(@TempDir dir: File) {
        // 없는 버전이라 JUnit을 선언했어도 받지 못함.
        val sample = SampleProject(dir, "6.1.99")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("src/test/kotlin/AgeTest.kt", ageTest)

        val output = sample.gradle("mutate", "-Pmutakt=true").buildAndFail().output

        assertTrue("Could not find org.junit:junit-bom:6.1.99" in output, output)
        assertFalse("no JUnit Platform" in output, output)
    }

    @Test
    fun `a test dependency that cannot be resolved stops only that module's mutate, when it runs`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        for (module in listOf("good", "bad")) {
            sample.module(module)
            sample.source("$module/src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
            sample.source("$module/src/test/kotlin/AgeTest.kt", ageTest)
        }
        // JUnit은 받지만 다른 테스트 의존성 하나를 받지 못함.
        File(dir, "bad/build.gradle.kts").appendText("\ndependencies { testRuntimeOnly(\"com.example.nothere:missing:1.0\") }\n")

        val output = sample.gradle(":bad:dependencies", "mutate", "-Pmutakt=true", "--continue").buildAndFail().output

        // 태스크 순서를 정할 때 멈추지 않아 의존성 보고서가 끝까지 나오고 다른 모듈의 `mutate`도 돎.
        assertTrue("com.example.nothere:missing:1.0 FAILED" in output, output)
        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), statuses(File(dir, "good")))
        // 이 모듈의 `mutate`는 실행할 때 Gradle의 해석 오류로 실패함.
        assertTrue("Execution failed for task ':bad:mutate'" in output, output)
        assertTrue("Could not find com.example.nothere:missing:1.0" in output, output)
    }

    @Test
    fun `a launcher without an engine gets the engine lines too`(@TempDir dir: File) {
        val sample = junit4Sample(dir, "dependencies { testRuntimeOnly(\"org.junit.platform:junit-platform-launcher:1.11.4\") }")

        val output = sample.gradle("mutate", "-Pmutakt=true").buildAndFail().output

        assertTrue("testRuntimeOnly(\"org.junit.vintage:junit-vintage-engine:" in output, output)
    }

    @ParameterizedTest
    @CsvSource("11, 5.14.5", "17, 6.1.3")
    fun `the suggested JUnit engine runs on the test target`(target: Int, version: String, @TempDir dir: File) {
        // Gradle은 테스트 의존성도 대상 Java에서 도는 것만 받음. JUnit 6은 Java 17부터 지원함.
        val sample = junit4Sample(
            dir,
            """
            java { targetCompatibility = JavaVersion.VERSION_$target }
            kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_$target) } }
            """,
        )
        val output = sample.gradle("mutate", "-Pmutakt=true").buildAndFail().output
        val engineLine = output.lines().first { "junit-vintage-engine" in it }.substringAfter(": ")
        assertEquals("testRuntimeOnly(\"org.junit.vintage:junit-vintage-engine:$version\")", engineLine.trim())
        File(dir, "build.gradle.kts").appendText("\ndependencies { $engineLine }\n")

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), statuses(dir))
    }

    @Test
    fun `an engine outside JUnit, such as Kotest, is enough`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        // JUnit의 엔진 없이 Kotest 엔진만 있음.
        File(dir, "build.gradle.kts").writeText(
            """
            plugins {
                kotlin("jvm")
                id("io.github.na2te.mutakt")
            }
            dependencies { testImplementation("io.kotest:kotest-runner-junit5:6.0.7") }
            tasks.test { useJUnitPlatform() }
            """.trimIndent(),
        )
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

        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), statuses(dir))
    }

    @Test
    fun `a jar that is not a zip is skipped, as the test JVM skips it`(@TempDir dir: File) {
        val sample = junit4Sample(dir, "dependencies { testRuntimeOnly(files(\"libs/broken.jar\")) }")
        // Git LFS 포인터만 남은 jar처럼 zip이 아닌 파일. 테스트 JVM은 열지 못하는 jar를 건너뜀.
        sample.source("libs/broken.jar", "version https://git-lfs.github.com/spec/v1")
        val output = sample.gradle("mutate", "-Pmutakt=true").buildAndFail().output
        val engineLine = output.lines().first { "junit-vintage-engine" in it }.substringAfter(": ")
        File(dir, "build.gradle.kts").appendText("\ndependencies { $engineLine }\n")

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), statuses(dir))
    }

    @ParameterizedTest
    @CsvSource(
        "junit:junit:4.13.2, useJUnit(), org.junit.Test, junit-vintage-engine",
        "org.testng:testng:7.10.2, useTestNG(), org.testng.annotations.Test, testng-engine",
    )
    fun `JUnit 4 and TestNG tests run once the engine line of the message is added`(
        framework: String,
        useFramework: String,
        testAnnotation: String,
        engine: String,
        @TempDir dir: File,
    ) {
        val sample = SampleProject(dir)
        val buildFile = File(dir, "build.gradle.kts")
        buildFile.writeText(
            """
            plugins {
                kotlin("jvm")
                id("io.github.na2te.mutakt")
            }
            dependencies { testImplementation("$framework") }
            tasks.test { $useFramework }
            mutakt { testExecution.set("junit") }
            """.trimIndent(),
        )
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import $testAnnotation

            class AgeTest {
                @Test fun adult() = check(isAdult(30))
            }
            """,
        )
        val output = sample.gradle("mutate", "-Pmutakt=true").buildAndFail().output
        // 사용자처럼 메시지의 줄을 그대로 붙여 넣음. 이 모듈에는 버전을 정해 줄 JUnit BOM이 없음.
        val engineLine = output.lines().first { engine in it }.substringAfter(": ")
        buildFile.appendText("\ndependencies { $engineLine }\n")

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), statuses(dir))
    }

    /** JUnit 4 테스트를 `useJUnit()`으로 돌리고 JUnit Platform 엔진은 없는 프로젝트. [script]를 빌드 스크립트 끝에 붙임. */
    private fun junit4Sample(dir: File, script: String): SampleProject {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").writeText(
            """
            plugins {
                kotlin("jvm")
                id("io.github.na2te.mutakt")
            }
            dependencies { testImplementation("junit:junit:4.13.2") }
            tasks.test { useJUnit() }
            mutakt { testExecution.set("junit") }
            """.trimIndent() + "\n" + script.trimIndent() + "\n",
        )
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.Test

            class AgeTest {
                @Test fun adult() = check(isAdult(30))
            }
            """,
        )
        return sample
    }

    private fun statuses(projectDir: File) = File(projectDir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] }
}
