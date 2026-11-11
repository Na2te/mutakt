package dev.mutakt.gradle

import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class CompilerWiringTest {
    @Test
    fun `mutants are compiled in only when requested`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        val catalog = File(dir, "build/mutakt/catalog/mutants.tsv")

        sample.gradle("compileKotlin").build()
        assertFalse(catalog.exists())

        sample.gradle("compileMutaktKotlin", "-Pmutakt=true").build()
        assertEquals(3, catalog.readLines().size, catalog.readText())

        sample.gradle("compileKotlin").build()
        assertEquals(3, catalog.readLines().size)
    }

    @Test
    fun `a mutated compile after a plain one comes from the build cache`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        val catalog = File(dir, "build/mutakt/catalog/mutants.tsv")
        sample.gradle("compileMutaktKotlin", "-Pmutakt=true", "--build-cache").build()
        sample.gradle("clean", "compileKotlin", "--build-cache").build()

        val result = sample.gradle("compileMutaktKotlin", "-Pmutakt=true", "--build-cache").build()

        assertEquals(TaskOutcome.FROM_CACHE, result.task(":compileMutaktKotlin")?.outcome, result.output)
        // 캐시에서 꺼낸 클래스의 변이체 목록도 함께 복원됨.
        assertEquals(3, catalog.readLines().size, catalog.readText())
    }

    @Test
    fun `changing one file keeps every file's mutants with distinct ids`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/A.kt", "fun a(x: Int) = x > 0")
        sample.source("src/main/kotlin/B.kt", "fun b(x: Int) = x < 10")
        val catalog = File(dir, "build/mutakt/catalog/mutants.tsv")
        sample.gradle("compileMutaktKotlin", "-Pmutakt=true").build()

        sample.source("src/main/kotlin/B.kt", "fun b(x: Int) = x < 20")
        sample.gradle("compileMutaktKotlin", "-Pmutakt=true").build()

        val rows = catalog.readLines().drop(1).map { it.split('\t') }
        assertEquals(listOf("A.kt", "A.kt", "B.kt", "B.kt"), rows.map { File(it[2]).name }.sorted())
        assertEquals(4, rows.map { it[0] }.toSet().size, catalog.readText())
    }

    @Test
    fun `sources generated into the build directory are not mutated`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        // KSP·Wire처럼 빌드 디렉터리에 소스를 쓰는 생성기를 흉내 냄. 빌드 디렉터리를 옮겨서 `build`라는 이름이 아니라
        // 실제 빌드 디렉터리를 빼는지 봄.
        File(dir, "build.gradle.kts").appendText(
            """

            layout.buildDirectory = file("out")
            kotlin.sourceSets.named("main") { kotlin.srcDir("out/generated") }
            """.trimIndent(),
        )
        sample.source("out/generated/Gen.kt", "fun generated(x: Int) = x >= 1")
        // 경로에 build·generated가 들어 있어도 직접 쓴 소스는 변이함.
        sample.source("src/main/kotlin/build/generated/Keep.kt", "package build.generated\nfun keep(x: Int) = x > 0")

        sample.gradle("compileMutaktKotlin", "-Pmutakt=true").build()

        val catalog = File(dir, "out/mutakt/catalog/mutants.tsv")
        val files = catalog.readLines().drop(1).map { File(it.split('\t')[2]).name }
        assertEquals(listOf("Keep.kt", "Keep.kt"), files, catalog.readText())
    }
}
