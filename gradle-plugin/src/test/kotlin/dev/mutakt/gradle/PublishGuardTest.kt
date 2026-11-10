package dev.mutakt.gradle

import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URI

/** 변이체를 넣어 컴파일한 클래스가 빌드 디렉터리 밖의 Maven·Ivy 저장소로 나가지 않는지 봄. */
class PublishGuardTest {
    private val publishTasks =
        listOf(":publishMavenPublicationToMavenRepository", ":publishIvyPublicationToIvyRepository")

    /** 프로젝트 안 [repo] 디렉터리의 Maven·Ivy 저장소로 배포하는 프로젝트. */
    private fun project(dir: File, repo: String = "out"): SampleProject {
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
                    maven { url = uri("$repo/maven") }
                    ivy { url = uri("$repo/ivy") }
                }
            }
            """.trimIndent(),
        )
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        return sample
    }

    private fun assertRefused(result: BuildResult) {
        assertTrue("mutakt: refusing to publish" in result.output, result.output)
        (publishTasks + ":publishMavenPublicationToMavenLocal")
            .forEach { assertEquals(TaskOutcome.FAILED, result.task(it)?.outcome, result.output) }
    }

    @Test
    fun `mutakt=true in gradle properties stops publishing, also from the configuration cache`(@TempDir dir: File) {
        val sample = project(dir)
        // -P나 ORG_GRADLE_PROJECT_mutakt로 켤 때와 같은 Gradle 속성임.
        sample.source("gradle.properties", "mutakt=true")
        // 막지 못해도 이 PC의 mavenLocal에 쓰지 않게 `out` 안으로 돌림.
        val args = arrayOf("publish", "publishToMavenLocal", "-Dmaven.repo.local=${File(dir, "out/m2")}")

        // `--continue`로 배포 태스크를 모두 돌림. 두 번째 빌드는 저장한 구성을 다시 씀.
        val stored = sample.gradle(*args, "--continue", "--configuration-cache").buildAndFail()
        val reused = sample.gradle(*args, "--continue", "--configuration-cache").buildAndFail()

        assertTrue("Reusing configuration cache" in reused.output, reused.output)
        assertRefused(stored)
        assertRefused(reused)
        assertFalse(File(dir, "out").exists())
    }

    @Test
    fun `tests can publish into the build directory of a mutated build, also from the configuration cache`(
        @TempDir dir: File,
    ) {
        val sample = project(dir, repo = "build/repo")
        // 테스트가 배포한 파일을 읽는 설정. `mutate`도 `test`가 의존하는 배포를 먼저 돌림.
        File(dir, "build.gradle.kts").appendText("\ntasks.test { dependsOn(\"publish\") }\n")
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

        // 두 번째 빌드는 저장한 구성을 다시 씀. 배포 태스크의 저장소 주소도 그 구성에서 읽음.
        sample.gradle("mutate", "-Pmutakt=true", "--configuration-cache").build()
        val reused = sample.gradle("mutate", "-Pmutakt=true", "--configuration-cache").build()

        assertTrue("Reusing configuration cache" in reused.output && "score 50%" in reused.output, reused.output)
        publishTasks.forEach { assertEquals(TaskOutcome.SUCCESS, reused.task(it)?.outcome, reused.output) }
    }

    @Test
    fun `only a file URL below the build directory counts as inside it`(@TempDir dir: File) {
        val build = File(dir, "build")

        assertTrue(isFileInside(File(build, "repo").toURI(), build))
        // 이름 앞부분이 같은 옆 디렉터리, `..`로 빠져나간 경로, 원격 주소, 주소가 없는 mavenLocal.
        assertFalse(isFileInside(File(dir, "build-old/repo").toURI(), build))
        assertFalse(isFileInside(File(build, "../out").toURI(), build))
        assertFalse(isFileInside(URI("https://repo.example.com/build/repo"), build))
        assertFalse(isFileInside(null, build))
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
