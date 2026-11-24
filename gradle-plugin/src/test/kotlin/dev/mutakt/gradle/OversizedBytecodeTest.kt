package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class OversizedBytecodeTest {
    @Test
    fun `a large external inline body falls back to original bytecode without losing other mutants`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "settings.gradle.kts").appendText("\ninclude(\":helpers\")\n")
        sample.source("helpers/build.gradle.kts", "plugins { kotlin(\"jvm\") }")
        sample.source("helpers/src/main/kotlin/Expanded.kt", """
            @Suppress("NOTHING_TO_INLINE")
            inline fun expanded(x: Int): Int {
                var total = 0
                ${(0 until 9000).joinToString("\n") { "total += x" }}
                return total
            }
        """)
        File(dir, "build.gradle.kts").appendText("\ndependencies { implementation(project(\":helpers\")) }\n" +
            "kotlin { compilerOptions { freeCompilerArgs.add(\"-Xbackend-threads=2\") } }\n")
        sample.source("src/main/kotlin/Age.kt", "@Suppress(\"NOTHING_TO_INLINE\")\ninline fun isAdult(age: Int) = age >= 18")
        sample.source("src/main/kotlin/Small.kt", "fun small(x: Int) = if (isAdult(x)) \"adult\" else \"child\"")
        sample.source("src/main/kotlin/Big.kt", """
            fun big(x: Int): Int {
                var total = expanded(x)
                if (isAdult(x)) total++
                ${(0 until 180).joinToString("\n") { "if (x < $it) total++" }}
                return total
            }
        """)
        sample.source("src/main/kotlin/OtherBig.kt", File(dir, "src/main/kotlin/Big.kt").readText()
            .replace("fun big(", "fun otherBig(").replace("total++", "total += 2"))
        sample.source("src/test/kotlin/AgeTest.kt", """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Assertions.assertTrue
            class AgeTest {
                @Test fun adult() = assertTrue(isAdult(30))
                @Test fun large() { assertEquals(18177, big(2)); assertEquals(18354, otherBig(2)) }
            }
        """)
        val result = sample.gradle("mutate", "-Pmutakt=true").build()
        val fallbackWarning = Regex("""JVM method (\S+) left unmutated""")
        assertEquals(listOf("BigKt.big(I)I", "OtherBigKt.otherBig(I)I"),
            fallbackWarning.findAll(result.output).map { it.groupValues[1] }.toList(), result.output)
        val catalog = File(dir, "build/mutakt/catalog/mutants.tsv")
        val rows = catalog.readLines().drop(1).map { it.split('\t') }
        assertEquals(4, rows.map { it[0] }.distinct().size)
        assertTrue(rows.all { it[2].endsWith("Age.kt") }, rows.toString())
        val scope = File(catalog.parentFile, "scope.tsv").readLines().map { it.split('\t') }
        assertTrue(scope.single { it[0] == "bytecode_fallback" && it[3] == "BigKt.big(I)I" }[4].endsWith("removed=361"))
        assertEquals(rows.map { it[0] }.toSet(), scope.filter { it[0] == "partial" }.map { it[3] }.toSet())
        assertTrue(scope.filter { it[0] == "partial" }.all { entry ->
            val mutant = rows.single { it[0] == entry[3] }
            entry[2] == mutant[3] && entry[4].endsWith(";column=${mutant[4]}")
        })
        val report = File(dir, "build/mutakt/report.tsv")
        fun verdicts() = report.readLines().map { it.split('\t') }.associate { listOf(it[1], File(it[2]).name, it[3], it[5]) to it[4] }
        val first = verdicts()
        assertEquals(listOf("KILLED", "KILLED", "SURVIVED", "SURVIVED"), first.values.sorted())
        // Change the order of the source roots. IDs can change but a source position keeps its verdict.
        val roots = listOf("Small", "Big", "OtherBig", "Age")
        roots.forEach { name ->
            val original = File(dir, "src/main/kotlin/$name.kt")
            sample.source("ordered/$name/$name.kt", original.readText())
            assertTrue(original.delete())
        }
        File(dir, "build.gradle.kts").appendText("\ntasks.compileKotlin { source(\"ordered/Small\", \"ordered/Big\", \"ordered/OtherBig\", \"ordered/Age\") }\n")
        sample.gradle("mutate", "-Pmutakt=true").build()
        assertEquals(first, verdicts())
        sample.source("src/test/kotlin/AgeTest.kt", """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.Assertions.assertEquals
            class AgeTest { @Test fun large() = assertEquals(18177, big(2)) }
        """)
        val onlyBig = sample.gradle("mutate", "-Pmutakt=true").build()
        assertEquals(listOf("SURVIVED", "SURVIVED", "SURVIVED", "SURVIVED"), verdicts().values.toList())
        assertEquals(4, onlyBig.output.lineSequence().count { "partial SURVIVED" in it }, onlyBig.output)
    }

    @Test
    fun `a method that fits after Kotlin optimization keeps its mutants and nested lambda mutants without a fallback`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        // 최적화 전에는 64KB를 넘는 모양이지만 Kotlin이 최적화하면 들어가는 함수. 되돌리지 않고 변이체가 모두 남아야 함.
        sample.source("src/main/kotlin/G.kt", """
            @Suppress("mutakt") fun sink(i: Int): Int = i
            fun g(x: Int): Int {
                val a = { y: Int -> y > x }
                val keep = listOf(1, 2, 3).count(a)
                ${"repeat(1) { sink(100) }\n                ".repeat(2042)}
                return keep
            }
        """)
        // 어느 값이 나왔는지 시험이 실패한 이름으로 가림: 0이면 `isZero`, 1이면 `isOne`, 3이면 `isThree`가 실패함.
        sample.source("src/test/kotlin/GTest.kt", """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Assertions.assertNotEquals
            import org.junit.jupiter.api.Test
            class GTest {
                @Test fun ordinary() = assertEquals(2, g(1))
                @Test fun isZero() = assertNotEquals(0, g(1))
                @Test fun isOne() = assertNotEquals(1, g(1))
                @Test fun isThree() = assertNotEquals(3, g(1))
            }
        """)
        val result = sample.gradle("mutate", "-Pmutakt=true").build()
        assertTrue("left unmutated" !in result.output, result.output)

        val catalog = File(dir, "build/mutakt/catalog/mutants.tsv").readLines().drop(1).map { it.split('\t') }
        assertEquals(listOf("ConditionalBoundary", "NegateComparison", "ZeroReturn"), catalog.map { it[1] }.sorted())
        val lambdaLine = File(dir, "src/main/kotlin/G.kt").readLines().indexOfFirst { "val a = " in it } + 1
        assertEquals(listOf("ConditionalBoundary", "NegateComparison"), catalog.filter { it[3].toInt() == lambdaLine }.map { it[1] }.sorted())
        val scope = File(dir, "build/mutakt/catalog/scope.tsv").readLines().map { it.split('\t') }
        assertTrue(scope.none { it[0] == "bytecode_fallback" || it[0] == "partial" }, scope.toString())

        // 켜지 않으면 g(1)은 2이고(대조 실행이 통과), 반환 변이체는 0, 람다의 두 변이체는 1과 3을 돌려줌.
        val rows = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t') }
        assertEquals(listOf("KILLED", "KILLED", "KILLED"), rows.map { it[4] })
        val failed = rows.associate { it[1] to it.drop(6).joinToString(" ") }
        for ((operator, test) in listOf("ZeroReturn" to "isZero", "NegateComparison" to "isOne", "ConditionalBoundary" to "isThree")) {
            val failures = failed.getValue(operator)
            assertTrue("ordinary" in failures && test in failures, "$operator $failures")
            assertTrue(listOf("isZero", "isOne", "isThree").filter { it != test }.none { it in failures }, "$operator $failures")
        }
    }
}
