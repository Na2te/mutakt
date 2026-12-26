package dev.mutakt.compiler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URLClassLoader

/** `@Suppress("mutakt")`가 붙은 선언과 식의 변이 범위를 확인함. */
class SuppressTest {
    @Test
    fun `functions and classes marked @Suppress("mutakt") get no mutants`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        compile(
            """
            fun isAdult(age: Int) = age >= 18
            @Suppress("mutakt") fun table(x: Int) = x < 1
            @Suppress("UNUSED_PARAMETER", "mutakt") fun unused(x: Int, y: Int) = x < 1
            @Suppress("mutakt") class Rules(val x: Int) {
                val positive = x > 0
                fun any(xs: List<Int>) = xs.any { it < x }
                class Nested { fun f(x: Int) = x < 1 }
            }
            @Suppress("unused") fun kept(x: Int) = x == 1
            """.trimIndent(),
            catalog,
            // 모르는 이름의 `@Suppress`를 컴파일러가 경고하면 -Werror(allWarningsAsErrors)를 켠 빌드가 실패함.
            arguments = listOf("-Werror"),
        )

        // 안쪽의 프로퍼티 초기값·람다·중첩 클래스도 빠짐. 다른 이름만 적은 `@Suppress`는 변이를 막지 않음.
        // `isAdult`·`kept`는 비교와 Boolean 반환값 변이체를 모두 받음. 막힌 함수·클래스는 반환값도 바꾸지 않음.
        assertEquals(
            listOf(1 to "NegateComparison", 1 to "ConditionalBoundary", 1 to "TrueReturn", 1 to "FalseReturn",
                9 to "NegateEquality", 9 to "TrueReturn", 9 to "FalseReturn"),
            MutantCatalog.read(catalog).map { it.line to it.operator },
        )
        val scope = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }
        assertEquals(
            listOf("function table", "function unused", "class Rules"),
            scope.filter { it[0] == "suppressed" }.map { it[3] },
        )
        val classRange = scope.single { it[0] == "skipped_range" && it[3] == "class Rules" }
        assertEquals("4", classRange[2])
        assertEquals("reason=suppressed;column=1;end_line=8;end_column=1", classRange[4])
    }

    @Test
    fun `properties, local variables and parameters marked @Suppress("mutakt") keep their code`(@TempDir dir: File) {
        // 줄마다 기대하는 것: 'S'는 변이체 없음, 'M'은 하나 이상, ' '는 보지 않음. 억제하지 않은 같은 모양의 쌍이 바로 뒤에 있어
        // 애너테이션이 없으면 그 코드가 변이됨을 함께 확인함.
        val lines = listOf(
            "fun cores() = Runtime.getRuntime().availableProcessors()" to ' ',
            "@Suppress(\"mutakt\") val limit = cores() > 2" to 'S',
            "val open = cores() > 1" to 'M',
            "class Box(val x: Int) {" to ' ',
            "    @Suppress(\"mutakt\") val positive = x > 0" to 'S',
            "    val kept = x > 1" to 'M',
            "    @Suppress(\"mutakt\") val negative: Boolean get() = x < 0" to 'S',
            "    val nonNegative: Boolean get() = x >= 0" to 'M',
            "    @Suppress(\"mutakt\") var count = 0" to ' ',
            "        set(value) { field = if (value < 0) 0 else value }" to 'S',
            "    var other = 0" to ' ',
            "        set(value) { field = if (value > 9) 9 else value }" to 'M',
            "    @Suppress(\"mutakt\") val lazyFlag by lazy { x > 1 }" to 'S',
            "    val lazyKept by lazy { x > 2 }" to 'M',
            "}" to ' ',
            "fun local(x: Int): Boolean {" to ' ',
            "    @Suppress(\"mutakt\") val a = x > 0" to 'S',
            "    val c = x == 1" to 'M',
            "    @Suppress(\"mutakt\") val b by lazy { x < 0 }" to 'S',
            "    val d by lazy { x > 5 }" to 'M',
            "    return a && b && c && d" to 'M',
            "}" to ' ',
            "fun defaults(" to ' ',
            "    @Suppress(\"mutakt\") x: Int = cores() + 1," to 'S',
            "    y: Int = cores() * 2," to 'M',
            ") = x - y" to 'M',
            "fun pick(x: Int) = when (@Suppress(\"mutakt\") val y = x + 1) {" to 'S',
            "    2 -> \"two\"" to 'M',
            "    else -> \"other \$y\"" to ' ',
            "}" to ' ',
            "fun pickKept(x: Int) = when (val z = x - 1) {" to 'M',
            "    3 -> \"three\"" to 'M',
            "    else -> \"other \$z\"" to ' ',
            "}" to ' ',
        )
        val catalog = File(dir, "catalog/mutants.tsv")
        catalog.parentFile.mkdirs()
        compile(lines.joinToString("\n") { it.first }, catalog, arguments = listOf("-Werror"))

        val mutated = MutantCatalog.read(catalog).groupBy({ it.line }, { it.operator })
        fun marked(mark: Char) = lines.indices.filter { lines[it].second == mark }.map { it + 1 }
        assertEquals(emptyMap<Int, List<String>>(), mutated.filterKeys { it in marked('S') }, "all mutants: $mutated")
        assertEquals(emptyList<Int>(), marked('M').filter { it !in mutated }, "all mutants: $mutated")
        // 억제한 선언은 Gradle 요약이 세도록 `scope.tsv`에 하나씩 남음.
        val scope = File(catalog.parentFile, SCOPE_FILE_NAME).readLines().drop(1).map { it.split('\t') }
        assertEquals(
            listOf(
                "2" to "property limit", "5" to "property positive", "7" to "property negative", "9" to "property count",
                "13" to "property lazyFlag", "17" to "variable a", "19" to "property b", "24" to "parameter x",
                "27" to "variable y",
            ),
            scope.filter { it[0] == "suppressed" }.map { it[2] to it[3] },
        )
    }

    @Test
    fun `expressions and statements marked @Suppress("mutakt") keep their code`(@TempDir dir: File) {
        val lines = listOf(
            "fun sink(b: Boolean) { if (b) println() }" to ' ',
            // 원본과 늘 같은 `ZeroReturn`과 산술 변이를 함께 뺌. 억제하지 않은 쌍은 둘 다 받음.
            "fun cancelled(x: Int) = @Suppress(\"mutakt\") (x - x)" to 'S',
            "fun cancelledKept(x: Int) = x - x" to 'M',
            // 식 안에서는 괄호로 묶은 부분만 빠짐. 곱셈과 비교, Boolean 반환값은 그대로 변이함.
            "fun mixed(x: Int) = (x * 3) > @Suppress(\"mutakt\") (x - 1)" to ' ',
            "fun statements(x: Int): Int {" to ' ',
            "    @Suppress(\"mutakt\") sink(x > 0)" to 'S',
            "    sink(x > 1)" to 'M',
            "    @Suppress(\"mutakt\") if (x == 5) sink(true)" to 'S',
            "    if (x == 6) sink(true)" to 'M',
            "    @Suppress(\"mutakt\") Thread { sink(x < 4) }.start()" to 'S',
            "    Thread { sink(x < 5) }.start()" to 'M',
            "    var z = x" to ' ',
            // 같은 줄에 쓰면 Kotlin은 대입의 왼쪽에만 붙이고 경고함. 문장 전체에는 줄을 바꿔 붙임.
            "    @Suppress(\"mutakt\")" to ' ',
            "    z = z / 2" to 'S',
            "    z = z / 3" to 'M',
            "    if (z > 100) {" to 'M',
            "        @Suppress(\"mutakt\") return x % 2" to 'S',
            "    }" to ' ',
            "    return x % 3" to 'M',
            "}" to ' ',
        )
        val catalog = File(dir, "catalog/mutants.tsv")
        catalog.parentFile.mkdirs()
        compile(lines.joinToString("\n") { it.first }, catalog, arguments = listOf("-Werror"))

        val mutated = MutantCatalog.read(catalog).groupBy({ it.line }, { it.operator })
        fun marked(mark: Char) = lines.indices.filter { lines[it].second == mark }.map { it + 1 }
        assertEquals(emptyMap<Int, List<String>>(), mutated.filterKeys { it in marked('S') }, "all mutants: $mutated")
        assertEquals(emptyList<Int>(), marked('M').filter { it !in mutated }, "all mutants: $mutated")
        assertEquals(
            listOf("ConditionalBoundary", "FalseReturn", "NegateComparison", "ReplaceArithmetic", "TrueReturn"),
            mutated[4].orEmpty().sorted(), "all mutants: $mutated",
        )
        val scope = File(catalog.parentFile, SCOPE_FILE_NAME).readLines().drop(1).map { it.split('\t') }
        assertEquals(
            listOf(2, 4, 6, 8, 10, 14, 17).map { it.toString() to "expression" },
            scope.filter { it[0] == "suppressed" }.map { it[2] to it[3] },
        )
    }

    @Test
    fun `an expression annotation follows imports, aliases and a same-named annotation`(@TempDir dir: File) {
        // 별칭으로 들여온 `kotlin.Suppress`와 완전한 이름은 빠짐. 바깥 `&&`는 괄호 안만 빠지고 나머지는 변이함.
        val aliased = File(dir, "aliased/mutants.tsv").apply { parentFile.mkdirs() }
        compile(
            "import kotlin.Suppress as Quiet\n" +
                "fun cancelled(x: Int) = @Quiet(\"mutakt\") (x - x)\n" +
                "fun both(a: Int, b: Int) = @kotlin.Suppress(\"mutakt\") (a > 0) && b > 1",
            aliased,
        )
        val byLine = MutantCatalog.read(aliased).groupBy({ it.line }, { it.operator })
        assertEquals(
            mapOf(3 to listOf("ConditionalBoundary", "FalseReturn", "NegateComparison", "ReplaceLogical", "TrueReturn")),
            byLine.mapValues { it.value.sorted() },
        )
        // 같은 패키지에 만든 `Suppress`는 `kotlin.Suppress`가 아니라 변이를 막지 않음. 완전한 이름은 여전히 막음.
        val shadowed = File(dir, "shadowed/mutants.tsv").apply { parentFile.mkdirs() }
        compile(
            "package p\n" +
                "@Target(AnnotationTarget.EXPRESSION) @Retention(AnnotationRetention.SOURCE)\n" +
                "annotation class Suppress(vararg val names: String)\n" +
                "fun mine(x: Int) = @Suppress(\"mutakt\") (x - 1)\n" +
                "fun theirs(x: Int) = @kotlin.Suppress(\"mutakt\") (x - 1)",
            shadowed,
        )
        assertEquals(
            mapOf(4 to listOf("ReplaceArithmetic", "ZeroReturn")),
            MutantCatalog.read(shadowed).groupBy({ it.line }, { it.operator }).mapValues { it.value.sorted() },
        )
    }

    @Test
    fun `expression suppression uses resolved annotation arguments including external constants`(@TempDir dir: File) {
        val dependency = compile(
            """
            package keys
            const val key = "mu" + "takt"
            const val unrelated = "unused"
            """.trimIndent(),
            enabled = false,
        ) as URLClassLoader
        val catalog = File(dir, "mutants.tsv")
        val source = """
            import keys.key as external
            import keys.unrelated
            typealias Quiet = kotlin.Suppress
            fun baseline(x: Int) = (x >= 4)
            fun comment(x: Int) = @Suppress("unused" /* previously "mutakt" */) (x >= 4)
            fun constant(x: Int) = @Suppress(external) (x >= 4)
            fun folded(x: Int) = @Suppress("mu" + "takt") (x >= 4)
            fun named(x: Int) = @Quiet(names = ["unused", external]) (x >= 4)
            fun other(x: Int) = @Suppress(unrelated, "MUTAKT") (x >= 4)
        """.trimIndent()
        dependency.use {
            compile(source, catalog, additionalClasspath = listOf(File(it.urLs.single().toURI())))
        }

        val counts = MutantCatalog.read(catalog).groupingBy { it.line }.eachCount()
        assertEquals(mapOf(4 to 4, 5 to 4, 9 to 4), counts)
        val scope = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }
        assertEquals(listOf("6", "7", "8"), scope.filter { it[0] == "suppressed" }.map { it[2] })
    }

    @Test
    fun `a file marked @file Suppress("mutakt") gets no mutants`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        compile("@file:Suppress(\"mutakt\")\nval adult = 18 > 0\nfun isAdult(age: Int) = age >= 18", catalog)
        assertEquals(emptyList<Mutant>(), MutantCatalog.read(catalog))
    }

    @Test
    fun explicitArrayArgumentsSuppressOnlyTheNamedDeclarations(@TempDir dir: File) {
        val source = """
            const val KEY = "mutakt"
            @Suppress(*arrayOf("unused", KEY)) fun spread(x: Int) = x + 1
            @Suppress(names = ["unused", KEY]) fun named(x: Int) = x + 2
            @Suppress(*arrayOf("unused")) fun kept(x: Int) = x + 3
            @Suppress("unused", *arrayOf(KEY)) fun mixed(x: Int) = x + 4
        """.trimIndent()
        val catalog = File(dir, "spread.tsv")
        val loader = compile(source, catalog)
        val sites = MutantCatalog.read(catalog)
        assertEquals(setOf(4), sites.map { it.line }.toSet(), sites.toString())
        assertEquals(2, loader.call("spread", 1))
        assertEquals(3, loader.call("named", 1))
        assertEquals(4, loader.call("kept", 1))
        assertEquals(5, loader.call("mixed", 1))
    }
}
