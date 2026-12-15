package dev.mutakt.gradle

import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Properties

private fun testResource(name: String) =
    Properties().apply { KotlinPluginVisibilityTest::class.java.getResourceAsStream(name)!!.use(::load) }

/** TestKit에서 기본으로 쓰는 Kotlin 버전. */
private val KOTLIN = testResource("/mutakt.properties").getProperty("kotlin")

/** mutakt 자신의 클래스·리소스 디렉터리. TestKit 클래스패스에 함께 있는 Kotlin Gradle 플러그인 jar는 뺌. */
private val MUTAKT_CLASSES = testResource("/plugin-under-test-metadata.properties")
    .getProperty("implementation-classpath")
    .split(File.pathSeparator)
    .filter { File(it).isDirectory }
    .joinToString { "\"${it.replace('\\', '/')}\"" }

/**
 * mutakt와 Kotlin Gradle 플러그인이 서로 다른 클래스로더에 올라간 빌드를 봄.
 *
 * 루트에 mutakt를 `apply false`로 두고 Kotlin/JVM 플러그인은 하위 모듈에만 두면 mutakt는 루트 클래스로더에 올라감.
 * 클래스로더는 부모 쪽만 봐서 mutakt는 하위 모듈의 Kotlin Gradle 플러그인을 못 봄. [SampleProject.gradle]은 TestKit이
 * 둘을 한 클래스로더에 올려 이 차이가 드러나지 않으므로 쓰지 않음.
 */
class KotlinPluginVisibilityTest {
    @Test
    fun `a mutated build keeps every file's mutants when mutakt sees only the Kotlin plugin API`(@TempDir dir: File) {
        val sample = mutaktAtRoot(dir)
        // 루트에 serialization 같은 Kotlin 컴파일러 플러그인을 두면 그 의존성인 Kotlin Gradle 플러그인 API만 mutakt 옆에 올라감.
        File(dir, "build.gradle.kts").appendText("\nplugins { kotlin(\"plugin.serialization\") version \"$KOTLIN\" apply false }\n")
        sample.source("app/src/main/kotlin/A.kt", "fun a(x: Int) = x > 0")
        sample.source("app/src/main/kotlin/B.kt", "fun b(x: Int) = x < 10")
        gradle(dir, ":app:compileMutaktKotlin", "-Pmutakt=true").build()

        sample.source("app/src/main/kotlin/B.kt", "fun b(x: Int) = x < 20")
        gradle(dir, ":app:compileMutaktKotlin", "-Pmutakt=true").build()

        // 증분 컴파일이 켜져 있으면 B.kt만 다시 컴파일해 목록에서 A.kt의 변이체가 빠짐.
        val catalog = File(dir, "app/build/mutakt/catalog/mutants.tsv")
        val rows = catalog.readLines().drop(1).map { it.split('\t') }
        assertEquals(List(4) { "A.kt" } + List(4) { "B.kt" }, rows.map { File(it[2]).name }.sorted(), catalog.readText())
        assertEquals(8, rows.map { it[0] }.toSet().size, catalog.readText())
    }

    @Test
    fun `a project where mutakt cannot see the Kotlin plugin is told where to declare it`(@TempDir dir: File) {
        mutaktAtRoot(dir)

        val output = gradle(dir, "help").buildAndFail().output

        val message = "mutakt cannot see the Kotlin Gradle plugin from project ':app'. " +
            "Declare the Kotlin plugin in the same plugins { } block as mutakt, or in the root build file, " +
            "for example kotlin(\"jvm\") version \"$KOTLIN\" apply false."
        assertTrue(message in output, output)
    }

    /**
     * 루트에 mutakt를 `apply false`로 두고 하위 모듈 `app`의 `plugins {}`에 Kotlin/JVM 플러그인과 mutakt를 적은 프로젝트.
     *
     * mutakt는 배포 전이라 루트 빌드 스크립트 클래스패스로 올림. `plugins {}`로 올릴 때와 같은 클래스로더임.
     */
    private fun mutaktAtRoot(dir: File) = SampleProject(dir).apply {
        source("build.gradle.kts", "buildscript { dependencies { classpath(files($MUTAKT_CLASSES)) } }")
        module("app")
        source(
            "app/build.gradle.kts",
            """
            plugins {
                kotlin("jvm") version "$KOTLIN"
                id("io.github.na2te.mutakt")
            }
            """,
        )
    }

    private fun gradle(dir: File, vararg args: String) =
        GradleRunner.create().withProjectDir(dir).withArguments(*args, *floorArgs(RELAXED_TIMEOUT_FLOOR_MILLIS), "--stacktrace")
            .withConsumerCoverage(dir)
            .forwardOutput()
}
