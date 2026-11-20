package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class NestedResultEncodingTest {
    @Test
    fun `a non UTF-8 Gradle JVM publishes Korean failure identifiers losslessly`(@TempDir dir: File) {
        val jdk = System.getProperty("mutakt.jdk17")
        assumeTrue(jdk != null, "needs JDK 17 for a non UTF-8 default charset")
        val sample = SampleProject(dir, published = true)
        sample.source("gradle.properties", """
            org.gradle.java.home=${jdk.replace('\\', '/')}
            org.gradle.jvmargs=-Dfile.encoding=windows-1252
        """)
        val build = File(dir, "build.gradle.kts")
        build.writeText("import java.nio.charset.Charset\n" + build.readText() + "\n" + """
            mutakt { testExecution.set("gradle"); failureRepeats.set(1) }
            val encoding = Charset.defaultCharset().name()
            tasks.test { systemProperty("outer.charset", encoding) }
        """.trimIndent())
        sample.source("src/main/kotlin/A.kt", "fun number(n: Int): Int = n")
        sample.source("src/test/kotlin/ATest.kt", """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.DisplayName
            import org.junit.jupiter.api.Test
            class ATest {
                @Test @DisplayName("한글 결과") fun numberIsPreserved() {
                    assertEquals("windows-1252", System.getProperty("outer.charset"))
                    assertEquals(2, number(2))
                }
            }
        """)
        sample.gradle("mutate", "-Pmutakt=true").build()
        val row = File(dir, "build/mutakt/report.tsv").readLines().single()
        assertTrue("\tKILLED\t" in row && "한글 결과" in row, row)
    }
}
