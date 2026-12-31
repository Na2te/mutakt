package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class LogicalMutationTest {
    @TempDir lateinit var temp: File
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    private val booleans = listOf(false, true)

    @Test
    fun aChainedEnumGuardPreservesTheNullSubjectCheck() {
        val source = """
            enum class E { A, B, C }
            @Suppress("UNCHECKED_CAST", "mutakt") fun <T> missing(): T = null as T
            fun check(allow: Boolean): String = try {
                when (val e = missing<E>()) {
                    else if (e == E.A || e == E.B) && allow -> "accepted"
                    else -> "other"
                }
            } catch (e: NullPointerException) { "NPE" }
        """.trimIndent()
        val catalog = File(temp, "chain.tsv")
        val ordinary = compile(source, enabled = false)
        val loader = compile(source, catalog)
        val joins = MutantCatalog.read(catalog).filter { it.operator == "ReplaceLogical" }
        assertEquals(2, joins.size)
        for (allow in booleans) {
            assertEquals("NPE", ordinary.call("check", allow))
            activeMutant = NO_MUTANT
            assertEquals("NPE", loader.call("check", allow))
            for (join in joins) {
                activeMutant = join.id
                assertEquals("NPE", loader.call("check", allow))
            }
        }
    }

    @Test
    fun `Boolean when expressions with only an else branch preserve their results`() {
        val source = """
            fun subjectless(flag: Boolean): Boolean = when { else -> flag }
            fun withSubject(flag: Boolean): Boolean = when (flag) { else -> !flag }
            fun twoBranches(flag: Boolean): Boolean = if (flag) false else true
            fun logical(a: Boolean, b: Boolean): Boolean = a && b
        """.trimIndent()
        val catalog = File(temp, "when.tsv")
        val ordinary = compile(source, enabled = false)
        val instrumented = compile(source, catalog)
        for (loader in listOf(ordinary, instrumented)) {
            for (flag in booleans) {
                assertEquals(flag, loader.call("subjectless", flag))
                assertEquals(!flag, loader.call("withSubject", flag))
                assertEquals(!flag, loader.call("twoBranches", flag))
            }
            assertEquals(false, loader.call("logical", false, true))
        }
        val logical = MutantCatalog.read(catalog).single { it.operator == "ReplaceLogical" }
        assertEquals(source.lineOf("logical"), logical.line)
        activeMutant = logical.id
        assertEquals(true, instrumented.call("logical", false, true))
    }

    @Test
    fun `and and or swap while keeping short circuit side effects of the chosen operator`() {
        val catalog = File(temp, "mutants.tsv")
        val loader = compile("""
            val log = StringBuilder()
            fun left(value: Boolean): Boolean { log.append("L"); return value }
            fun right(value: Boolean): Boolean { log.append("R"); return value }
            fun and(a: Boolean, b: Boolean): String { log.clear(); val result = left(a) && right(b); return "${'$'}log${'$'}result" }
            fun or(a: Boolean, b: Boolean): String { log.clear(); val result = left(a) || right(b); return "${'$'}log${'$'}result" }
        """, catalog)
        // `left`·`right`의 Boolean 반환값 변이체 뒤에 `and`·`or`의 `&&`·`||`. `and`·`or`는 String을 돌려줌.
        assertEquals(List(2) { listOf("TrueReturn", "FalseReturn") }.flatten() + List(2) { "ReplaceLogical" },
            MutantCatalog.read(catalog).map { it.operator })
        val (andId, orId) = MutantCatalog.read(catalog).filter { it.operator == "ReplaceLogical" }.map { it.id }

        fun expected(or: Boolean, a: Boolean, b: Boolean): String {
            val log = StringBuilder("L")
            val result = if (or) a || b.also { log.append("R") } else a && b.also { log.append("R") }
            return "$log$result"
        }
        for (a in booleans) for (b in booleans) {
            activeMutant = NO_MUTANT
            assertEquals(expected(or = false, a, b), loader.call("and", a, b), "and $a $b")
            assertEquals(expected(or = true, a, b), loader.call("or", a, b), "or $a $b")
            activeMutant = andId
            assertEquals(expected(or = true, a, b), loader.call("and", a, b), "mutated and $a $b")
            activeMutant = orId
            assertEquals(expected(or = false, a, b), loader.call("or", a, b), "mutated or $a $b")
        }
    }

    @Test
    fun `exceptions happen only where the chosen operator evaluates them`() {
        val loader = compile("""
            fun fail(): Boolean = throw IllegalStateException("right")
            fun failLeft(): Boolean = throw IllegalStateException("left")
            fun and(a: Boolean): Any = try { a && fail() } catch (e: IllegalStateException) { e.message!! }
            fun or(a: Boolean): Any = try { a || fail() } catch (e: IllegalStateException) { e.message!! }
            fun leftFirst(): Any = try { failLeft() && fail() } catch (e: IllegalStateException) { e.message!! }
        """)
        assertEquals(listOf(false, "right"), booleans.map { loader.call("and", it) })
        assertEquals(listOf("right", true), booleans.map { loader.call("or", it) })
        activeMutant = "#0"
        assertEquals(listOf("right", true), booleans.map { loader.call("and", it) })
        activeMutant = "#1"
        assertEquals(listOf(false, "right"), booleans.map { loader.call("or", it) })
        for (id in listOf(NO_MUTANT, "#2")) {
            activeMutant = id
            assertEquals("left", loader.call("leftFirst"))
        }
    }

    @Test
    fun `nested chains mutate each operator separately without copying operands`() {
        val catalog = File(temp, "chain.tsv")
        val source = """
            val log = StringBuilder()
            fun v(name: String, value: Boolean): Boolean { log.append(name); return value }
            fun chain(a: Boolean, b: Boolean, c: Boolean): String { log.clear(); val r = v("a", a) && v("b", b) || v("c", c); return "${'$'}log${'$'}r" }
        """.trimIndent()
        val loader = compile(source, catalog)
        // `v`의 Boolean 반환값 변이체 둘 뒤에 안쪽 `&&`, 바깥 `||` 순서임. 왼쪽 피연산자는 같은 자리에서 시작하지만
        // 각각 자기 연산자 자리를 가리킴.
        val mutants = MutantCatalog.read(catalog)
        assertEquals(listOf("TrueReturn", "FalseReturn", "ReplaceLogical", "ReplaceLogical"), mutants.map { it.operator })
        val (inner, outer) = mutants.filter { it.operator == "ReplaceLogical" }
        val lines = source.lines()
        assertEquals(listOf("&&", "||"), listOf(inner, outer).map { lines[it.line - 1].substring(it.column - 1, it.column + 1) })

        fun expected(innerOr: Boolean, outerOr: Boolean, a: Boolean, b: Boolean, c: Boolean): String {
            val log = StringBuilder()
            fun v(name: String, value: Boolean) = value.also { log.append(name) }
            val inner = if (innerOr) v("a", a) || v("b", b) else v("a", a) && v("b", b)
            val result = if (outerOr) inner || v("c", c) else inner && v("c", c)
            return "$log$result"
        }
        val cases = listOf(NO_MUTANT to (false to true), inner.id to (true to true), outer.id to (false to false))
        for ((id, operators) in cases) for (a in booleans) for (b in booleans) for (c in booleans) {
            activeMutant = id
            assertEquals(expected(operators.first, operators.second, a, b, c), loader.call("chain", a, b, c), "$id $a $b $c")
        }
    }

    @Test
    fun `platform and nullable operands keep the regular unboxing failures`() {
        val source = """
            import dev.mutakt.compiler.JavaBooleans
            fun platformLeft(b: Boolean): Any = try { JavaBooleans.missing() && b } catch (e: NullPointerException) { "NPE" }
            fun platformRight(a: Boolean): Any = try { a && JavaBooleans.missing() } catch (e: NullPointerException) { "NPE" }
            fun nullable(a: Boolean?, b: Boolean?): Any = try { a!! || b!! } catch (e: NullPointerException) { "NPE" }
        """
        val regular = compile(source, enabled = false)
        val catalog = File(temp, "nullable.tsv")
        val loader = compile(source, catalog)
        assertEquals(List(3) { "ReplaceLogical" }, MutantCatalog.read(catalog).map { it.operator })
        for (a in booleans) {
            assertEquals(regular.call("platformLeft", a), loader.call("platformLeft", a))
            assertEquals(regular.call("platformRight", a), loader.call("platformRight", a))
            for (b in listOf(null, false, true)) assertEquals(regular.call("nullable", a, b), loader.call("nullable", a, b))
        }
        assertEquals(listOf(false, "NPE"), booleans.map { loader.call("platformRight", it) })
        activeMutant = "#0"
        assertEquals("NPE", loader.call("platformLeft", true))
        activeMutant = "#1"
        assertEquals(listOf("NPE", true), booleans.map { loader.call("platformRight", it) })
        activeMutant = "#2"
        assertEquals("NPE", loader.call("nullable", null, true))
        assertEquals(false, loader.call("nullable", false, null))
        assertEquals("NPE", loader.call("nullable", true, null))
        assertEquals(true, loader.call("nullable", true, true))
    }

    @Test
    fun `a logical edit that loses the required member receiver is excluded`() {
        val source = """fun text(x: Any): Any = x is String && x.startsWith("a")"""
        val failure = assertThrows(IllegalStateException::class.java) {
            compile(source.replace("&&", "||"), enabled = false)
        }
        assertTrue(failure.message.orEmpty().contains("unresolved reference 'startsWith'", ignoreCase = true), failure.message)
        val catalog = File(temp, "mutants.tsv")
        val loader = compile(source, catalog)
        assertEquals(false, loader.call("text", 1))
        assertEquals(true, loader.call("text", "abc"))
        assertTrue(MutantCatalog.read(catalog).none { it.operator == "ReplaceLogical" })
        val skip = File(temp, SCOPE_FILE_NAME).readLines().map { it.split('\t') }
            .single { it[0] == "smart_cast_skipped" && it[3] == "ReplaceLogical" }
        assertEquals("1", skip[2])
        assertEquals("column=${source.indexOf("&&") + 1}", skip[4])
    }

    @Test
    fun `when commas and guards stay as the backend lowers them while user logic inside them is mutated`() {
        val source = """
            import dev.mutakt.compiler.JavaStrings
            enum class E { A, B, C }
            @Suppress("UNCHECKED_CAST") fun <T> nul(): T = null as T
            fun commas(x: Int) = when (x) { 1, 2 -> "a"; 3, 4 -> "b"; else -> "c" }
            fun guard(x: Int, ok: Boolean) = when (x) { 1 if ok -> "a"; 3 -> "b"; else -> "c" }
            fun guardLogic(x: Int, a: Boolean, b: Boolean) = when (x) { 1 if a && b -> "a"; else -> "c" }
            fun elseIf(x: Int, a: Boolean, b: Boolean) = when (x) { 1 -> "a"; else if a || b -> "b"; else -> "c" }
            fun strings(): Any = try { when (JavaStrings.lyingNotNull()) { "a", "b" -> 1; "c" -> 2; "d" -> 3; else -> 4 } } catch (e: NullPointerException) { "NPE" }
            fun entries(a: Boolean, b: Boolean): Any = try { when (nul<E>()) { E.A, E.B -> 1; else if a && b -> 2; else -> 3 } } catch (e: NullPointerException) { "NPE" }
            fun types(x: Any) = when (x) { is String, is Int -> "a"; !is Long -> "b"; else -> "c" }
            fun ranges(x: Int) = when (x) { in 1..3, !in 0..9 -> "a"; else -> "b" }
        """
        val regular = compile(source, enabled = false)
        val catalog = File(temp, "when.tsv")
        val loader = compile(source, catalog)
        val logical = MutantCatalog.read(catalog).filter { it.operator == "ReplaceLogical" }
        // guard 안의 `&&`, `else if`의 `||`·`&&`만 사용자가 쓴 식임. `,`와 guard를 이은 식은 컴파일러가 만든 것임.
        assertEquals(listOf("guardLogic", "elseIf", "entries").map(source::lineOf), logical.map { it.line })
        assertEquals("NPE", regular.call("strings"))
        for (x in 0..11) {
            for (a in booleans) for (b in booleans) {
                assertEquals(regular.call("guardLogic", x, a, b), loader.call("guardLogic", x, a, b))
                assertEquals(regular.call("elseIf", x, a, b), loader.call("elseIf", x, a, b))
                assertEquals(regular.call("guard", x, a), loader.call("guard", x, a))
            }
            assertEquals(regular.call("commas", x), loader.call("commas", x))
            assertEquals(regular.call("ranges", x), loader.call("ranges", x))
        }
        for (x in listOf<Any>("s", 1, 2L, 3.0)) assertEquals(regular.call("types", x), loader.call("types", x))
        for (id in listOf(NO_MUTANT) + logical.map { it.id }) {
            activeMutant = id
            assertEquals("NPE", loader.call("strings"))
            for (a in booleans) for (b in booleans) assertEquals(regular.call("entries", a, b), loader.call("entries", a, b))
        }
        activeMutant = logical[0].id
        assertEquals("a", loader.call("guardLogic", 1, true, false))
        activeMutant = logical[1].id
        assertEquals("c", loader.call("elseIf", 5, true, false))
    }

    @Test
    fun `assignments in the right operand happen only when the chosen operator evaluates it`() {
        // `val y: Int; if (c && run { y = 1; true }) use(y)`는 Kotlin이 `y`가 초기화되지 않았다며 컴파일하지 않음. 그래서
        // 오른쪽을 건너뛰게 바꿔도 초기화하지 않은 변수를 읽는 코드는 생기지 않음.
        val loader = compile("""
            fun assigned(c: Boolean): Int { var y = 0; if (c && run { y = 1; true }) return y; return y - 1 }
        """)
        assertEquals(listOf(-1, 1), booleans.map { loader.call("assigned", it) })
        activeMutant = "#0"
        assertEquals(listOf(1, 0), booleans.map { loader.call("assigned", it) })
    }

    @Test
    fun `logical operators count toward the method size limit`() {
        val catalog = File(temp, "size.tsv")
        val output = StringBuilder()
        compile(
            "fun many(a: Boolean, b: Boolean): Int { var c = 0\n" +
                (0 until 600).joinToString("\n") { "if (a && b) c = c xor $it" } + "\nreturn c }",
            catalog,
            output = output,
        )
        // `&&` 600개(2~601행)와 `return c`의 반환값 변이 하나가 지점 601개임. 앞의 500개(2~501행)만 변이하고 `&&`마다
        // ReplaceLogical 하나뿐임.
        val mutants = MutantCatalog.read(catalog)
        assertEquals(List(500) { "ReplaceLogical" }, mutants.map { it.operator })
        assertEquals((2..501).toList(), mutants.map { it.line })
        assertTrue(
            "function many partly mutated: 500 of 601 mutation points fit safely in its JVM method; " +
                "points from line 502 on are not mutated" in output,
            "$output",
        )
    }

    @Test
    fun `long left-nested chains compile where plain Kotlin does`() {
        // 고리마다 재귀하면 400개쯤에서 StackOverflowError가 났음. Kotlin 자체는 500개 가까이 컴파일함.
        val terms = 400
        val source = """
            fun all(a: IntArray): Boolean = ${(0 until terms).joinToString(" && ") { "a[$it] > 0" }}
            fun any(s: String): Boolean = ${(0 until terms).joinToString(" || ") { "s == \"k$it\"" }}
        """.trimIndent()
        val regular = compile(source, enabled = false)
        val catalog = File(temp, "long.tsv")
        val loader = compile(source, catalog)
        // 첫 항만 거짓이면 `&&` 사슬은 거짓, 마지막 키만 맞으면 `||` 사슬은 참임.
        val firstFails = IntArray(terms) { if (it == 0) 0 else 1 }
        val inputs = listOf("all" to IntArray(terms) { 1 }, "all" to firstFails, "any" to "k${terms - 1}", "any" to "x")
        fun values(loader: ClassLoader) = inputs.map { (name, input) -> loader.call(name, input) }
        assertEquals(listOf(true, false, true, false), values(regular))
        for (id in listOf(NO_MUTANT, "#99999")) {
            activeMutant = id
            assertEquals(values(regular), values(loader), id)
        }
        // 맨 안쪽 `&&`를 `||`로 바꾸면 `(a[0] > 0 || a[1] > 0) && …`라 첫 항이 거짓이어도 참임.
        val line = source.lines().first()
        val innermost = MutantCatalog.read(catalog).single { it.operator == "ReplaceLogical" && it.line == 1 && it.column == line.indexOf("&&") + 1 }
        activeMutant = innermost.id
        assertEquals(listOf(true, true, true, false), values(loader))
    }
}

/** 이 소스에서 `fun [name](`이 있는 줄의 1부터 센 번호. */
private fun String.lineOf(name: String) = lines().indexOfFirst { "fun $name(" in it } + 1
