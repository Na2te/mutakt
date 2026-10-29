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
        sample.source("core/src/main/kotlin/Adult.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "app/src/main/kotlin/Ticket.kt",
            """fun ticket(age: Int) = if (isAdult(age)) "adult" else if (age < 6) "free" else "child"""",
        )
        // 나이 6을 확인하지 않아 app의 경계 변이체는 살아남아야 함. 18은 확인하므로, 번호가 겹쳐 core의 경계
        // 변이체가 같이 켜지면 이 변이체가 잡힌 것으로 잘못 나옴.
        sample.source(
            "app/src/test/kotlin/TicketTest.kt",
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

        sample.gradle(":app:mutate", "-Pmutakt=true").build()

        val statuses = File(dir, "app/build/mutakt/report.tsv").readLines().map { it.split('\t').let { row -> row[1] to row[4] } }
        assertEquals(listOf("NegateComparison" to "KILLED", "ConditionalBoundary" to "SURVIVED"), statuses)
    }
}
