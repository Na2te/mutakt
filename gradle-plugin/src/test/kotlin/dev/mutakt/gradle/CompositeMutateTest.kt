package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files

class CompositeMutateTest {
    @Test
    fun `a nested test can use a build included on the command line`(@TempDir dir: File) {
        val app = SampleProject(File(dir, "app").apply { mkdirs() }, published = true)
        val helper = File(dir, "test fixtures/test-helper").apply { mkdirs() }
        File(helper, "settings.gradle.kts").writeText("rootProject.name = \"test-helper\"")
        File(helper, "build.gradle.kts").writeText(
            """
            val marker = layout.buildDirectory.file("fixture.txt")
            tasks.register("prepareFixture") {
                outputs.file(marker)
                doLast { marker.get().asFile.writeText("ready") }
            }
            """.trimIndent(),
        )
        File(app.dir, "build.gradle.kts").appendText(
            "\n" + """
            dependencies { testRuntimeOnly("org.junit.platform:junit-platform-launcher") }
            val fixtureBuild = gradle.includedBuild("test-helper")
            tasks.test { dependsOn(fixtureBuild.task(":prepareFixture")) }
            mutakt { testExecution.set("gradle") }
            """.trimIndent(),
        )
        app.source("src/main/kotlin/Value.kt", "fun value() = 7")
        app.source(
            "src/test/kotlin/ValueTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            import java.io.File

            class ValueTest {
                @Test fun usesFixture() {
                    assertEquals("ready", File("../test fixtures/test-helper/build/fixture.txt").readText())
                    assertTrue(value() >= 0)
                }
            }
            """,
        )
        val include = arrayOf("--include-build", "../test fixtures/test-helper")
        app.gradle("test", *include).build()
        val marker = File(helper, "build/fixture.txt")
        assertEquals("ready", marker.readText())
        Files.delete(marker.toPath())

        app.gradle("mutate", "-Pmutakt=true", *include).build()

        val row = File(app.dir, "build/mutakt/report.tsv").readLines().single()
        assertEquals("SURVIVED", row.split('\t')[4])
    }

    @Test
    fun `the mutate tasks of a root build and an included build take turns`(@TempDir dir: File) {
        val shared = File(dir, "shared").apply { mkdirs() }
        val app = SampleProject(File(dir, "app").apply { mkdirs() }, published = true)
        val lib = SampleProject(File(dir, "lib").apply { mkdirs() }, published = true)
        File(dir, "app/settings.gradle.kts").appendText("\nincludeBuild(\"../lib\")\n")
        // 변이 실행마다 표식 파일을 만들고 잠시 머묾. 두 빌드의 변이 실행이 겹치면 표식이 이미 있어 overlap이 생김.
        for (sample in listOf(app, lib)) {
            sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
            sample.source(
                "src/test/kotlin/AgeTest.kt",
                """
                import org.junit.jupiter.api.Assertions.assertTrue
                import org.junit.jupiter.api.Test
                import java.io.File

                class AgeTest {
                    @Test fun adult() {
                        val busy = File("${shared.invariantSeparatorsPath}/busy")
                        val active = System.getProperty("mutakt.mutant") != null
                        if (active && !busy.createNewFile()) File("${shared.invariantSeparatorsPath}/overlap").createNewFile()
                        try {
                            Thread.sleep(500)
                        } finally {
                            if (active) busy.delete()
                        }
                        assertTrue(isAdult(30))
                    }
                }
                """,
            )
        }

        app.gradle("mutate", ":lib:mutate", "--parallel", "-Pmutakt=true").build()

        for (module in listOf("app", "lib")) {
            val rows = File(dir, "$module/build/mutakt/report.tsv").readLines()
            assertEquals(4, rows.size, "$module: $rows")
            assertFalse(rows.any { "UNSTABLE" in it }, "$module: $rows")
        }
        assertFalse(File(shared, "overlap").exists(), "mutation runs of the two builds overlapped")
    }
}
