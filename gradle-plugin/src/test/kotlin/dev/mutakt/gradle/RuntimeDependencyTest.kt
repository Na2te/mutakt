package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File

/** `-Pmutakt=true`가 사용자 모듈에 붙이는 런타임이 그 모듈의 Java 대상 버전·kotlin-stdlib 버전·잠금 파일과 부딪치지 않는지 봄. */
class RuntimeDependencyTest {
    @Test
    fun `a module targeting Java 8 can be mutated`(@TempDir dir: File) {
        // JUnit 6은 Java 17 이상이 필요해 JUnit 5를 씀.
        val sample = SampleProject(dir, "5.14.4")
        File(dir, "build.gradle.kts").appendText(
            """

            java {
                sourceCompatibility = JavaVersion.VERSION_1_8
                targetCompatibility = JavaVersion.VERSION_1_8
            }
            kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_1_8) } }
            """.trimIndent(),
        )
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

        val statuses = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] }
        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), statuses)
    }

    @ParameterizedTest
    @ValueSource(strings = ["1.7.22", "1.9.25"])
    fun `the kotlin-stdlib version the module pins stays in the mutation build`(stdlib: String, @TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText("\nkotlin { coreLibrariesVersion = \"$stdlib\" }\n")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        // 기준 실행과 변이체 실행 모두 고정한 stdlib에서 돌아야 함. 버전이 바뀌면 기준 실행이 실패함.
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class AgeTest {
                @Test fun stdlib() = assertEquals("$stdlib", KotlinVersion.CURRENT.toString())
                @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        val statuses = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] }
        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), statuses)
    }

    @Test
    fun `one lockfile works for regular builds and -Pmutakt=true`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText("\ndependencyLocking { lockAllConfigurations() }\n")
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
        val lockfile = File(dir, "gradle.lockfile")
        sample.gradle("dependencies", "--write-locks").build()
        val written = lockfile.readText()

        sample.gradle("mutate", "-Pmutakt=true").build()
        // 변이 빌드에서 다시 써도 내용이 같아야 함. 그래야 어느 빌드에서 쓴 잠금 파일로도 평소 빌드가 돎.
        sample.gradle("dependencies", "--write-locks", "-Pmutakt=true").build()

        assertEquals(written, lockfile.readText())
        // 사용자 의존성은 계속 잠김.
        assertTrue("org.junit.jupiter:junit-jupiter:6.1.3=" in written, written)
    }

    private fun ageSources(sample: SampleProject) {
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
    }

    private val strict = "dependencyLocking { lockAllConfigurations(); lockMode.set(LockMode.STRICT) }"

    @Test
    fun `mutakt applied after a locked configuration was resolved shares the lockfile without warnings`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        // Gradle은 잠근 구성을 처음 해석할 때 잠금 설정을 굳힘. 이 스크립트는 그 뒤에 mutakt를 적용함.
        // 변이 런타임은 사용자 구성이 아닌 전용 구성에 있어 늦은 적용에도 잠금 파일이 같음.
        sample.source(
            "build.gradle.kts",
            """
            plugins {
                kotlin("jvm")
                id("io.github.na2te.mutakt") apply false
            }
            $strict
            println(configurations.create("tools").files)
            apply(plugin = "io.github.na2te.mutakt")
            dependencies {
                testImplementation(platform("org.junit:junit-bom:6.1.3"))
                testImplementation("org.junit.jupiter:junit-jupiter")
            }
            tasks.test { useJUnitPlatform() }
            """,
        )
        ageSources(sample)
        val lockfile = File(dir, "gradle.lockfile")

        sample.gradle("dependencies", "--write-locks").build()
        val regular = lockfile.readText()
        sample.gradle("dependencies", "--write-locks", "-Pmutakt=true").build()
        assertEquals(regular, lockfile.readText())

        val mutated = sample.gradle("mutate", "-Pmutakt=true").build().output
        assertFalse("before mutakt was applied" in mutated, mutated)
        val statuses = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] }
        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), statuses)
    }

    @Test
    fun `a user ignoredDependencies setting does not put mutakt artifacts into the lockfile`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText("\n$strict\ndependencyLocking { ignoredDependencies.set(emptySet()) }\n")
        ageSources(sample)
        val lockfile = File(dir, "gradle.lockfile")

        sample.gradle("dependencies", "--write-locks").build()
        val regular = lockfile.readText()
        sample.gradle("dependencies", "--write-locks", "-Pmutakt=true").build()

        assertEquals(regular, lockfile.readText())
        assertFalse("io.github.na2te" in regular, regular)
        sample.gradle("mutate", "-Pmutakt=true").build()
        val statuses = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] }
        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), statuses)
    }

    @Test
    fun `a module without mutakt that depends on one with mutakt keeps its lockfile`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        ageSources(sample)
        File(dir, "settings.gradle.kts").appendText("\ninclude(\":app\")\n")
        sample.source(
            "app/build.gradle.kts",
            """
            plugins { kotlin("jvm") }
            dependencies {
                implementation(project(":"))
                testImplementation(platform("org.junit:junit-bom:6.1.3"))
                testImplementation("org.junit.jupiter:junit-jupiter")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            }
            tasks.test { useJUnitPlatform() }
            $strict
            """,
        )
        sample.source(
            "app/src/test/kotlin/AppTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class AppTest {
                @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )
        val lockfile = File(dir, "app/gradle.lockfile")

        sample.gradle(":app:dependencies", "--write-locks").build()
        val regular = lockfile.readText()
        sample.gradle(":app:dependencies", "--write-locks", "-Pmutakt=true").build()

        assertEquals(regular, lockfile.readText())
        assertFalse("mutakt" in regular, regular)
        sample.gradle(":app:test", "-Pmutakt=true").build()
    }

    @Test
    fun `the mutation runtime stays out of the test configurations`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        ageSources(sample)

        val output = sample.gradle("dependencies", "--configuration", "testRuntimeClasspath", "-Pmutakt=true").build().output

        assertFalse("mutakt-runtime" in output, output)
    }
}
