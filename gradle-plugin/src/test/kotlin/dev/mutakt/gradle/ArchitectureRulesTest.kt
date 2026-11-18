package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File

/** ArchUnit 규칙이 모든 변이 지점이 부르는 `MutantSwitch`를 막는 경우와 README가 안내하는 두 해법을 실제 빌드로 확인함. */
class ArchitectureRulesTest {
    private val guidance = "an architecture rule rejects dev.mutakt.runtime.MutantSwitch"

    private fun project(dir: File, allowed: List<String>, tag: Boolean = false): SampleProject {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText(
            """

            dependencies {
                testImplementation("com.tngtech.archunit:archunit:1.4.1")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            }
            ${if (tag) "tasks.test { useJUnitPlatform { if (providers.gradleProperty(\"mutakt\").orNull == \"true\") excludeTags(\"architecture\") } }" else ""}
            """.trimIndent(),
        )
        sample.source("src/main/kotlin/app/Age.kt", "package app\n\nfun isAdult(age: Int) = age >= 18")
        val packages = allowed.joinToString { "\"$it\"" }
        sample.source(
            "src/test/kotlin/apptest/ArchitectureTest.kt",
            """
            package apptest

            import com.tngtech.archunit.core.importer.ClassFileImporter
            import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes
            import org.junit.jupiter.api.Tag
            import org.junit.jupiter.api.Test

            class ArchitectureTest {
                ${if (tag) "@Tag(\"architecture\")" else ""}
                @Test fun onlyAllowedDependencies() {
                    // 클래스패스에 두 번 있는 클래스는 importPackages가 뒤의 원본을 읽음. 변이 빌드에서 앞에 놓이는 변이 클래스를
                    // 읽으려고 첫 위치만 가져옴. 평소 빌드에서는 그 위치가 원본임.
                    val first = Thread.currentThread().contextClassLoader.getResources("app").nextElement()
                    val imported = ClassFileImporter().importUrl(first)
                    classes().that().resideInAPackage("app..")
                        .should().onlyDependOnClassesThat().resideInAnyPackage($packages)
                        .check(imported)
                }
            }
            """,
        )
        sample.source(
            "src/test/kotlin/apptest/AgeTest.kt",
            """
            package apptest

            import app.isAdult
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class AgeTest {
                @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )
        return sample
    }

    private val base = listOf("app..", "java.lang..", "kotlin..", "org.jetbrains.annotations..")
    private val withRuntime = base + "dev.mutakt.runtime.."

    private fun statuses(dir: File) = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] }

    @ParameterizedTest
    @ValueSource(strings = ["without-runtime", "with-runtime", "with-runtime-and-violation", "tag-excluded"])
    fun `architecture rules and mutation builds`(scenario: String, @TempDir dir: File) {
        when (scenario) {
            "without-runtime" -> {
                val sample = project(dir, base)
                sample.gradle("test").build()
                val output = sample.gradle("mutate", "-Pmutakt=true").buildAndFail().output
                assertTrue("tests fail without any mutant" in output, output)
                assertTrue(guidance in output, output)
            }
            "with-runtime" -> {
                val sample = project(dir, withRuntime)
                sample.gradle("test").build()
                sample.gradle("mutate", "-Pmutakt=true").build()
                assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), statuses(dir))
            }
            "with-runtime-and-violation" -> {
                val sample = project(dir, withRuntime)
                sample.source("src/main/kotlin/app/Bad.kt", "package app\n\nfun bad() = java.util.UUID.randomUUID()")
                sample.gradle("test").buildAndFail()
                val output = sample.gradle("mutate", "-Pmutakt=true").buildAndFail().output
                assertTrue("tests fail without any mutant" in output, output)
                // 사용자 코드의 진짜 위반은 그대로 보이고, MutantSwitch 안내는 붙지 않음.
                assertFalse(guidance in output, output)
            }
            "tag-excluded" -> {
                val sample = project(dir, base, tag = true)
                sample.gradle("test").build()
                sample.gradle("mutate", "-Pmutakt=true").build()
                assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), statuses(dir))
            }
            else -> error(scenario)
        }
    }
}
