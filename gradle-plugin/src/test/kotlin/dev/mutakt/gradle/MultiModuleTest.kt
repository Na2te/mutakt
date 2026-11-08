package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class MultiModuleTest {
    @Test
    fun `mutants of a dependency module stay off while the app's mutants run`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.module("core")
        sample.module("app", "core")
        writeTicketSources(sample, core = "core/", app = "app/")

        sample.gradle(":app:mutate", "-Pmutakt=true").build()

        assertEquals(listOf("NegateComparison" to "KILLED", "ConditionalBoundary" to "SURVIVED"), statuses(File(dir, "app")))
    }

    @Test
    fun `modules whose paths have the same hash code do not share mutants`(@TempDir dir: File) {
        // ":Aa".hashCode() == ":BB".hashCode()
        val sample = SampleProject(dir)
        sample.module("Aa")
        sample.module("BB", "Aa")
        writeTicketSources(sample, core = "Aa/", app = "BB/")

        sample.gradle(":BB:mutate", "-Pmutakt=true").build()

        assertEquals(listOf("NegateComparison" to "KILLED", "ConditionalBoundary" to "SURVIVED"), statuses(File(dir, "BB")))
    }

    @Test
    fun `mutants of an included build with the same name stay off`(@TempDir dir: File) {
        // 두 빌드 모두 rootProject.name이 common이고 경로도 `:`로 같음.
        val sample = SampleProject(dir)
        File(dir, "settings.gradle.kts").appendText("\nrootProject.name = \"common\"\nincludeBuild(\"lib\")\n")
        File(dir, "build.gradle.kts").appendText("\ndependencies { implementation(\"lib:common\") }\n")
        val lib = File(dir, "lib").apply { mkdirs() }
        SampleProject(lib)
        File(lib, "settings.gradle.kts").appendText("\nrootProject.name = \"common\"\n")
        File(lib, "build.gradle.kts").appendText("\ngroup = \"lib\"\n")
        writeTicketSources(sample, core = "lib/", app = "")

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("NegateComparison" to "KILLED", "ConditionalBoundary" to "SURVIVED"), statuses(dir))
    }

    @Test
    fun `a comma in the folder and the module name does not break the mutated build`(@TempDir dir: File) {
        // 쉼표가 컴파일러 플러그인 옵션 두 개에 모두 들어감. 목록 파일 경로(빌드 디렉터리)와 모듈 경로임.
        val root = File(dir, "a,b").apply { mkdirs() }
        val sample = SampleProject(root)
        sample.module("core")
        sample.module("c,d", "core")
        writeTicketSources(sample, core = "core/", app = "c,d/")

        sample.gradle(":c,d:mutate", "-Pmutakt=true").build()

        assertEquals(listOf("NegateComparison" to "KILLED", "ConditionalBoundary" to "SURVIVED"), statuses(File(root, "c,d")))
    }

    @Test
    fun `a module name outside ASCII still turns its mutants on`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.module("core")
        sample.module("cafe", "core")
        // 디렉터리 이름은 ASCII로 둠. 시스템 코드 페이지에 없는 글자가 디렉터리에 있으면 평소 `test`부터 실패함.
        File(dir, "settings.gradle.kts").appendText("\nproject(\":cafe\").name = \"café\"\n")
        writeTicketSources(sample, core = "core/", app = "cafe/")

        sample.gradle(":café:mutate", "-Pmutakt=true").build()

        // `é`가 없는 코드 페이지(한국어 Windows의 MS949 등)에서 번호가 깨지면 변이체가 켜지지 않아 모두 놓친 것으로 나옴.
        assertEquals(listOf("NegateComparison" to "KILLED", "ConditionalBoundary" to "SURVIVED"), statuses(File(dir, "cafe")))
    }

    /**
     * core 쪽 `isAdult`를 쓰는 app 쪽 `ticket`과 그 테스트를 씀.
     *
     * 나이 6을 확인하지 않아 app의 경계 변이체는 살아남아야 함. 18은 확인하므로, 번호가 겹쳐 core의 경계 변이체가
     * 같이 켜지면 이 변이체가 잡힌 것으로 잘못 나옴.
     */
    private fun writeTicketSources(sample: SampleProject, core: String, app: String) {
        sample.source("${core}src/main/kotlin/Adult.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "${app}src/main/kotlin/Ticket.kt",
            """fun ticket(age: Int) = if (isAdult(age)) "adult" else if (age < 6) "free" else "child"""",
        )
        sample.source(
            "${app}src/test/kotlin/TicketTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Test

            class TicketTest {
                @Test fun adult() = assertEquals("adult", ticket(30))
                @Test fun justAdult() = assertEquals("adult", ticket(18))
                @Test fun child() = assertEquals("child", ticket(10))
                @Test fun free() = assertEquals("free", ticket(3))
            }
            """,
        )
    }

    private fun statuses(projectDir: File) = File(projectDir, "build/mutakt/report.tsv").readLines()
        .map { it.split('\t').let { row -> row[1] to row[4] } }
}
