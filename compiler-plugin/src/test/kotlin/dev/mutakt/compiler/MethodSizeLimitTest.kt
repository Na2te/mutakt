package dev.mutakt.compiler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * JVM 메서드 크기 제한을 지키면서 변이할 수 있는 지점을 빠뜨리거나 중복 집계하지 않는지 확인함.
 */
class MethodSizeLimitTest {
    @Test
    fun `suppressed comparisons and implicit Elvis checks leave room for the next comparison`(@TempDir dir: File) {
        val source = buildString {
            appendLine("class Check(x: Int, y: Int) {")
            appendLine("    @Suppress(\"mutakt\") val ignored = run {")
            repeat(501) { appendLine("        x < $it") }
            appendLine("        x")
            appendLine("    }")
            appendLine("    val keep = x < y")
            appendLine("}")
            appendLine("fun fallback(x: Int?, y: Int): Boolean {")
            repeat(501) { appendLine("    x ?: y") }
            appendLine("    return y > 3")
            appendLine("}")
            appendLine("@Suppress(\"mutakt\") fun observe() = listOf(Check(1, 3).keep, fallback(null, 2))")
        }
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val sites = MutantCatalog.read(catalog)
        val expected = listOf("val keep = x < y", "return y > 3")
        val lines = source.lines()
        for (op in listOf("NegateComparison", "ConditionalBoundary")) {
            assertEquals(expected, sites.filter { it.operator == op }.map { lines[it.line - 1].trim() })
        }
        assertFalse(File(dir, SCOPE_FILE_NAME).readLines().any { it.startsWith("size_limit\t") })
        assertEquals(listOf(true, false), loader.call("observe"))
    }

    @Test
    fun `folded keys and enum entries each use a single comparison in the method limit`(@TempDir dir: File) {
        val source = buildString {
            appendLine("const val K = 2")
            appendLine("fun choose(x: Int) = when (x) {")
            repeat(265) { appendLine("    (K + $it) * 2 -> $it") }
            appendLine("    else -> -1")
            appendLine("}")
            appendLine("enum class Choice { " + (0 until 260).joinToString { "C$it" } + " }")
            appendLine("fun plan(x: Choice) = when (x) {")
            repeat(260) { appendLine("    Choice.C$it -> $it") }
            appendLine("}")
            appendLine("@Suppress(\"mutakt\") fun observe() = listOf(choose(532), plan(Choice.C259))")
        }
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val sites = MutantCatalog.read(catalog)
        val keys = source.lines().mapIndexedNotNull { i, line ->
            (i + 1).takeIf { "->" in line && "else" !in line }
        }
        assertEquals(keys, sites.filter { it.operator == "NegateEquality" }.map { it.line })
        assertFalse(sites.any { it.operator == "ReplaceArithmetic" })
        assertFalse(File(dir, SCOPE_FILE_NAME).readLines().any { it.startsWith("size_limit\t") })
        assertEquals(listOf(264, 259), loader.call("observe"))
    }

    @Test
    fun `the size limit accounts for the number of edits on each return`(@TempDir dir: File) {
        val source = buildString {
            appendLine("class Box(val value: Int)")
            appendLine("fun opaque(x: Int): Box {")
            appendLine("    val sink = StringBuilder()")
            repeat(501) { appendLine("    sink.append(x + 1)") }
            appendLine("    return Box(x)")
            appendLine("}")
            appendLine("fun boolean(x: Int, flag: Boolean): Boolean {")
            appendLine("    val sink = StringBuilder()")
            repeat(499) { appendLine("    sink.append(x + 1)") }
            appendLine("    return flag")
            appendLine("}")
        }
        val catalog = File(dir, "mutants.tsv")
        val compiled = compile(source, catalog)
        assertEquals(true, compiled.call("boolean", 1, true))
        assertEquals(false, compiled.call("boolean", 1, false))
        val lines = source.lines()
        val opaqueAddition = lines.indexOfFirst { "return Box(x)" in it } // line before the 1-based return
        val booleanReturn = lines.indexOfFirst { "return flag" in it } + 1
        val scope = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }
        fun rows(kind: String, method: String) = scope.filter { it[0] == kind && it[3] == "function $method" }
            .map { it[2] to it[4] }
        assertEquals(listOf(opaqueAddition.toString() to "reason=size_limit;end_line=$opaqueAddition"), rows("skipped_range", "opaque"))
        assertEquals(listOf(booleanReturn.toString() to "reason=size_limit;end_line=$booleanReturn"), rows("skipped_range", "boolean"))
        assertEquals(listOf("mutated=499;points=501;first_skipped_line=$booleanReturn"), rows("size_limit", "boolean").map { it.second })
        assertEquals(emptyList<String>(), MutantCatalog.read(catalog).filter { it.line == booleanReturn }.map { it.operator })
    }

    @Test
    fun `a function over the limit mutates its first points and reports where skipping starts`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val output = StringBuilder()
        val loader = compile(
            "fun isAdult(age: Int) = age >= 18\n" +
                "fun count(x: Int): Int {\nvar c = 0\n${numberedLines(1000) { "if (x < $it) c++" }}\nreturn c\n}\n" +
                "fun pick(x: Int) = if (x < 0) -1 else when (x) {\n${numberedLines(600) { "$it -> $it" }}\nelse -> -1\n}",
            catalog,
            output = output,
            // 이 경고로 -Werror(allWarningsAsErrors)를 켠 빌드가 실패하면 안 됨.
            arguments = listOf("-Werror"),
        )

        assertEquals(994, loader.call("count", 5))
        // `count`는 2~1005행이고 비교는 4~1003행임. 앞 500개(4~503행)만 NegateComparison과 ConditionalBoundary를 받고 마지막의
        // `return c`(1004행)는 지점 1001번째라 빠짐.
        val mutants = MutantCatalog.read(catalog)
        val inCount = mutants.filter { it.line in 2..1005 }
        assertEquals((4..503).flatMap { listOf(it to "NegateComparison", it to "ConditionalBoundary") }, inCount.map { it.line to it.operator })
        // pick reserves one point for its return, one for x < 0, and the remaining 498 for literal cases.
        assertEquals(
            listOf("NegateComparison", "ConditionalBoundary", "TrueReturn", "FalseReturn"),
            mutants.filter { it.line == 1 }.map { it.operator },
        )
        val pick = mutants.filter { it.line > 1005 }
        assertEquals(listOf("NegateComparison", "ConditionalBoundary") + List(498) { "NegateEquality" } + "ZeroReturn",
            pick.map { it.operator })
        assertEquals((1007..1504).toList(), pick.filter { it.operator == "NegateEquality" }.map { it.line })
        assertEquals(599, loader.call("pick", 599))
        assertTrue(
            "Source.kt:2:1: warning: mutakt: function count partly mutated: 500 of 1001 mutation points fit safely in its " +
                "JVM method; points from line 504 on are not mutated" in output,
            "$output",
        )
        assertTrue("function pick partly mutated: 500 of 602 mutation points" in output, "$output")
    }

    @Test
    fun `exactly the limit is fully mutated and one more is cut at the last point`(@TempDir dir: File) {
        for ((points, expectedLines) in listOf(500 to 500, 501 to 500)) {
            val catalog = File(dir, "mutants$points.tsv")
            val output = StringBuilder()
            // 반환값이 없고 `sink++`는 변이 대상이 아니라, 지점은 비교뿐임.
            compile(
                "var sink = 0\nfun f(x: Int) {\n${numberedLines(points) { "if (x < $it) sink++" }}\n}",
                catalog,
                output = output,
                arguments = listOf("-Werror"),
            )

            val mutants = MutantCatalog.read(catalog)
            assertEquals(expectedLines * 2, mutants.size)
            assertEquals((3 until 3 + expectedLines).toList(), mutants.map { it.line }.distinct())
            if (points == 500) {
                assertFalse("mutakt" in output, "$output")
            } else {
                assertTrue("function f partly mutated: 500 of 501 mutation points" in output, "$output")
                assertTrue("points from line 503 on are not mutated" in output, "$output")
            }
        }
    }

    @Test
    fun `a suppressed local initializer leaves the last comparison within the method budget`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val source = buildString {
            appendLine("var sink = 0")
            appendLine("fun count(x: Int) {")
            appendLine("    @Suppress(\"mutakt\") val skip = x < -1")
            appendLine("    if (skip) sink++")
            repeat(500) { appendLine("    if (x < $it) sink++") }
            appendLine("}")
        }
        compile(source, catalog)

        val sites = MutantCatalog.read(catalog)
        val last = source.lines().indexOfFirst { "x < 499" in it } + 1
        assertEquals(listOf("NegateComparison", "ConditionalBoundary"), sites.filter { it.line == last }.map { it.operator })
        assertEquals(1_000, sites.size)
        assertFalse(File(dir, SCOPE_FILE_NAME).useLines { lines -> lines.any { it.startsWith("size_limit\t") } })
    }

    @Test
    fun `initializers that run in one constructor or static initializer are counted together`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val output = StringBuilder()
        compile(
            "fun isAdult(age: Int) = age >= 18\n" +
                "val seed = System.nanoTime().toInt()\n${numberedLines(1000) { "val top$it = seed < $it" }}\n" +
                "class Flags(x: Int) {\ninit { check(x > -1) }\n${numberedLines(1000) { "val f$it = x < $it" }}\n}",
            catalog,
            output = output,
        )

        // 프로퍼티 하나에는 비교가 하나뿐이라 하나씩 세면 모두 변이되어 컴파일이 실패함. 함께 세면 500개만 앞에서부터 변이함.
        val mutants = MutantCatalog.read(catalog)
        assertEquals(listOf("NegateComparison", "ConditionalBoundary", "TrueReturn", "FalseReturn"), mutants.filter { it.line == 1 }.map { it.operator })
        assertEquals((3..502).toList(), mutants.filter { it.line in 3..1002 }.map { it.line }.distinct())
        // `init`의 `x > -1`이 먼저이고 `f0`~`f498`이 이어서 500개임.
        assertEquals(listOf(1004) + (1005..1503), mutants.filter { it.line >= 1004 }.map { it.line }.distinct())
        assertTrue("Source.kt:2:1: warning: mutakt: initializers of Source.kt partly mutated: 500 of 1000 mutation points" in output, "$output")
        assertTrue("Source.kt:1004:1: warning: mutakt: initializers of Flags partly mutated: 500 of 1001 mutation points" in output, "$output")
    }

    @Test
    fun `lambdas inlined into a function count toward that function`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val output = StringBuilder()
        compile(
            "fun isAdult(age: Int) = age >= 18\n" +
                "fun countAll(xs: List<Int>): Int {\nvar c = 0\n" +
                "${numberedLines(300) { "xs.forEach { if (it < $it) c++ }" }}\n" +
                "${numberedLines(300) { "IntArray(1) { if (it < $it) c++; it }" }}\nreturn c\n}",
            catalog,
            output = output,
        )

        // `forEach`와 `IntArray(1) { }`의 람다는 `countAll`의 메서드 안에 펼쳐짐. 람다마다 따로 세면 모두 변이되어 컴파일이
        // 실패함. 함께 세면 앞의 500개(4~503행)만 변이하고 504행부터는 빠짐. 마지막 `return c`는 601번째 지점임.
        val mutants = MutantCatalog.read(catalog).filter { it.line > 1 }
        assertEquals((4..503).flatMap { listOf(it to "NegateComparison", it to "ConditionalBoundary") }, mutants.map { it.line to it.operator })
        assertTrue(
            "function countAll partly mutated: 500 of 601 mutation points fit safely in its JVM method; " +
                "points from line 504 on are not mutated" in output,
            "$output",
        )
    }

    @Test
    fun `inlined lambda copies are charged per copy when cutting`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val output = StringBuilder()
        val loader = compile(
            "inline fun twice(first: Int = 1, second: Int = 2, block: (Int) -> Unit) { block(first); block(second) }\n" +
                "fun countAll(): Int {\nvar c = 0\n${numberedLines(300) { "twice { if (it < $it) c++ }" }}\nreturn c\n}",
            catalog,
            output = output,
            arguments = listOf("-Werror"),
        )

        // 람다 하나가 두 번 펼쳐져 비교 하나가 지점 둘로 셈. 500은 250개이고 251번째(254행)부터는 람다 안의 비교도 변이하지 않음.
        // 켜진 변이체가 없으면 `it`이 1과 2일 때만 세어 595임.
        assertEquals(595, loader.call("countAll"))
        val mutants = MutantCatalog.read(catalog)
        assertEquals((4..253).flatMap { listOf(it to "NegateComparison", it to "ConditionalBoundary") }, mutants.map { it.line to it.operator })
        assertTrue(
            "function countAll partly mutated: 500 of 601 mutation points fit safely in its JVM method; " +
                "points from line 254 on are not mutated" in output,
            "$output",
        )
    }

    @Test
    fun `lambdas and local classes that become their own JVM methods are counted apart`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val output = StringBuilder()
        compile(
            "fun rules(): List<(Int) -> Boolean> {\n" +
                "class Local { fun count(x: Int): Int {\nvar c = 0\n" +
                "${numberedLines(300) { "if (x < $it) c++" }}\nreturn c\n} }\n" +
                "return listOf(\n${numberedLines(300) { "{ it < $it }," }}\n{ Local().count(it) > 0 })\n}",
            catalog,
            output = output,
        )

        // `listOf`는 인라인 함수가 아니라서 람다마다 따로 메서드가 됨. 지역 클래스의 메서드도 따로임. `rules`에 모두 더해
        // 세면 상한을 넘어 601개 비교의 변이체를 모두 잃음. 지역 클래스의 `return c`가 반환값 변이체 하나를 더함. 람다의
        // 결과와 List를 돌려주는 `rules`는 반환값 변이 대상이 아님.
        val mutants = MutantCatalog.read(catalog)
        assertEquals(1203, mutants.size)
        assertEquals(listOf("ZeroReturn"), mutants.map { it.operator }.filter { it.endsWith("Return") })
        assertFalse("not mutated" in output, "$output")
    }

    @Test
    fun `a lambda over the limit is left unmutated alone, not its function or an object in it`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val output = StringBuilder()
        compile(
            "fun build(x: Int): Int {\nvar c = 0\n${numberedLines(300) { "if (x < $it) c++" }}\n" +
                "val o = object {\n${numberedLines(300) { "val a$it = x < $it" }}\n}\n" +
                "val check: (Int) -> Int = { y ->\nvar d = 0\n${numberedLines(1000) { "if (y < $it) d++" }}\nd\n}\n" +
                "return c + check(x) + o.hashCode()\n}",
            catalog,
            output = output,
        )

        // 람다는 따로 메서드가 되어 람다만 상한을 넘음. `build`에 더해 세면 `build`도 변이체를 잃음. 람다를 따로 검사하지
        // 않으면 모두 변이되어 컴파일이 실패함. 익명 객체의 초기값은 그 객체의 생성자에 들어감. `build`에 더하면 600개로
        // 상한을 넘음. 비교 600개의 변이체 1200개, 마지막 `+` 둘, `build`의 Int 반환 하나. 람다의 결과 `d`는 대상이 아님.
        // 람다는 앞의 500개 비교(607~1106행)만 변이해 변이체 1000개를 더함.
        val mutants = MutantCatalog.read(catalog)
        assertEquals(2203, mutants.size)
        assertEquals((607..1106).toList(), mutants.filter { it.line in 607..1606 }.map { it.line }.distinct())
        assertEquals(listOf("ReplaceArithmetic", "ReplaceArithmetic", "ZeroReturn"), mutants.takeLast(3).map { it.operator })
        assertTrue(
            "Source.kt:605:27: warning: mutakt: lambda partly mutated: 500 of 1000 mutation points fit safely in its JVM " +
                "method; points from line 1107 on are not mutated" in output,
            "$output",
        )
        assertFalse("function build" in output, "$output")
    }

    @Test
    fun `a function with much code of its own gets a lower limit`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val output = StringBuilder()
        compile(
            "fun isAdult(age: Int) = age >= 18\n" +
                "fun step(op: Int, p: Int, m: IntArray) {\nvar r = 0\nvar s = 0\nvar t = 0\nvar u = 0\nwhen (op) {\n" +
                numberedLines(450) {
                    "$it -> { val v = m[(p xor $it) and 1023]; if (v > $it) r = (r shl 5) xor v else r = r xor (v shl 3); " +
                        "s = s xor r xor $it; t = (t shl 4) xor (s ushr 5); u = u xor (t shl 1) xor $it; " +
                        "m[(p xor $it xor 1) and 1023] = u and 255 }"
                } + "\n}\nm[0] = r xor s xor t xor u\n}",
            catalog,
            output = output,
        )

        // Each case has one literal comparison and one user comparison. Large bodies reduce the 500-point limit.
        val used = Regex("function step partly mutated: (\\d+) of 900 mutation points").find(output)?.groupValues?.get(1)?.toInt()
        assertTrue(used != null && used in 1 until 500, "$output")
        val step = MutantCatalog.read(catalog).filter { it.line > 1 }
        val sites = List(450) { listOf(listOf("NegateEquality"), listOf("NegateComparison", "ConditionalBoundary")) }.flatten()
        assertEquals(sites.take(used!!).flatten(), step.map { it.operator })
        assertTrue("Source.kt:2:1: warning: mutakt: function step partly mutated" in output, "$output")
    }

    /** [count]줄의 소스. 줄마다 0부터 센 순번으로 [line]을 불러 만듦. */
    private fun numberedLines(count: Int, line: (Int) -> String) = (0 until count).joinToString("\n", transform = line)
}
