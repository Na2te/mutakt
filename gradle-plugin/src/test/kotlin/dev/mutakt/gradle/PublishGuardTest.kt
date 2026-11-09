package dev.mutakt.gradle

import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** 변이체를 넣어 컴파일한 클래스가 Maven·Ivy 저장소로 나가지 않는지 봄. */
class PublishGuardTest {
    private val publishTasks =
        listOf(":publishMavenPublicationToMavenRepository", ":publishIvyPublicationToIvyRepository")

    /** 프로젝트 안 `out`의 Maven·Ivy 저장소로 배포하는 프로젝트. */
    private fun project(dir: File): SampleProject {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText(
            """

            apply(plugin = "maven-publish")
            apply(plugin = "ivy-publish")
            group = "g"
            version = "1"
            configure<PublishingExtension> {
                publications {
                    create<MavenPublication>("maven") { from(components["java"]) }
                    create<IvyPublication>("ivy") { from(components["java"]) }
                }
                repositories {
                    maven { url = uri("out/maven") }
                    ivy { url = uri("out/ivy") }
                }
            }
            """.trimIndent(),
        )
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        return sample
    }

    private fun assertRefused(result: BuildResult) {
        assertTrue("mutakt: refusing to publish" in result.output, result.output)
        publishTasks.forEach { assertEquals(TaskOutcome.FAILED, result.task(it)?.outcome, result.output) }
    }

    @Test
    fun `mutakt=true in gradle properties stops publishing, also from the configuration cache`(@TempDir dir: File) {
        val sample = project(dir)
        // -P나 ORG_GRADLE_PROJECT_mutakt로 켤 때와 같은 Gradle 속성임.
        sample.source("gradle.properties", "mutakt=true")

        // `--continue`로 Maven·Ivy 배포 태스크를 둘 다 돌림. 두 번째 빌드는 저장한 구성을 다시 씀.
        val stored = sample.gradle("publish", "--continue", "--configuration-cache").buildAndFail()
        val reused = sample.gradle("publish", "--continue", "--configuration-cache").buildAndFail()

        assertTrue("Reusing configuration cache" in reused.output, reused.output)
        assertRefused(stored)
        assertRefused(reused)
        assertFalse(File(dir, "out").exists())
    }

    @Test
    fun `a regular build publishes as before`(@TempDir dir: File) {
        val sample = project(dir)

        sample.gradle("publish").build()

        val pom = File(dir, "out/maven").walkTopDown().single { it.extension == "pom" }
        assertFalse("mutakt-runtime" in pom.readText(), pom.readText())
        assertTrue(File(dir, "out/ivy").exists())
    }
}
