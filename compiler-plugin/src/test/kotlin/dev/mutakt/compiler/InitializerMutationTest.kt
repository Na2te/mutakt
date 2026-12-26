package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URLClassLoader

class InitializerMutationTest {
    @AfterEach
    fun reset() {
        activeMutant = NO_MUTANT
    }

    @Test
    fun `property initializers and init blocks are mutated`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(
            """
            val top = System.getProperty("none") == null
            class Member {
                val field = System.getProperty("none") == null
                val fromInit: Boolean
                init { fromInit = System.getProperty("none") == null }
                companion object { val inCompanion = System.getProperty("none") == null }
            }
            object Single { val inObject = System.getProperty("none") == null }
            val lazily by lazy { System.getProperty("none") == null }
            fun readTop() = top
            fun readField() = Member().field
            fun readInit() = Member().fromInit
            fun readCompanion() = Member.inCompanion
            fun readObject() = Single.inObject
            fun readLazy() = lazily
            """,
            catalog,
        )
        val mutants = MutantCatalog.read(catalog)
        val idOnLine = mutants.filter { it.operator == "NegateEquality" }.associate { it.line to it.id }
        assertEquals(setOf(2, 4, 6, 7, 9, 10), idOnLine.keys)
        // 초기값 비교 하나씩과, Boolean을 돌려주는 `read…` 함수마다 반환값 변이체 둘.
        assertEquals(
            List(6) { "NegateEquality" } + List(6) { listOf("TrueReturn", "FalseReturn") }.flatten(),
            mutants.map { it.operator },
        )
        assertEquals((11..16).flatMap { listOf(it, it) }, mutants.drop(6).map { it.line })

        // static 값은 클래스를 처음 쓸 때 한 번 계산되므로, 변이체를 켠 뒤 처음 읽음. companion 값은 바깥 클래스 `Member`를
        // 처음 쓸 때 계산되어서 `Member()`를 만드는 것보다 먼저 읽음.
        listOf(2 to "readTop", 7 to "readCompanion", 4 to "readField", 6 to "readInit", 9 to "readObject", 10 to "readLazy")
            .forEach { (line, reader) ->
                activeMutant = idOnLine.getValue(line)
                assertEquals(false, loader.call(reader), reader)
            }
    }

    @Test
    fun `constants stay alone and a bodyless enum entry argument is mutated`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(
            """
            const val CONSTANT = 1 > 0
            enum class Flag(val on: Boolean) { A(System.getProperty("none") == null) }
            fun readConstant() = CONSTANT
            """,
            catalog,
        )

        // `const val`은 그대로이고 `readConstant`는 상수 `true`가 펼쳐진 반환이라 FalseReturn만 받음. 항목 인자의 비교는 변이함.
        val mutants = MutantCatalog.read(catalog)
        assertEquals(listOf("NegateEquality" to 3, "FalseReturn" to 4), mutants.map { it.operator to it.line }.sortedBy { it.second })
        assertEquals(true, loader.call("readConstant"))
        activeMutant = mutants.single { it.operator == "FalseReturn" }.id
        assertEquals(false, loader.call("readConstant"))
        // `Flag`는 ID를 켠 뒤 처음 읽음.
        activeMutant = mutants.single { it.operator == "NegateEquality" }.id
        val flag = loader.loadClass("Flag")
        assertEquals(false, flag.getMethod("getOn").invoke(flag.enumConstants.single()))
    }

    @Test
    fun `enum entry arguments of plain, empty-body and overriding entries match one-operator edits`(@TempDir dir: File) {
        // `probe`는 level을 돌려줌. 0이면 경계, 1이면 양수, -1이면 던짐. 클래스 초기화는 로더마다 한 번이라 값마다 새 로더를 씀.
        // 보조 함수는 모두 @Suppress("mutakt")라 변이체는 항목 인자의 비교 여섯 개뿐임.
        val header = """
            private var level = 0
            val events = StringBuilder()
            @Suppress("mutakt") fun useLevel(n: Int) { level = n }
            @Suppress("mutakt") fun traceText() = events.toString()
            @Suppress("mutakt") fun log(s: String): String { events.append(s).append(';'); return s }
            @Suppress("mutakt") fun probe(n: Int): Int { log("probe" + n); check(level >= 0) { "boom" }; return level }
        """.trimIndent()
        fun enumSource(name: String, ops: Map<Int, String> = emptyMap()) = """
            enum class $name(val label: String, val on: Boolean) {
                PLAIN("p", probe(1) ${ops[0] ?: ">"} 0),
                EMPTY("e", probe(2) ${ops[1] ?: ">"} 0) {},
                BODY("b", probe(3) ${ops[2] ?: ">"} 0) { override fun tag() = "body" };
                open fun tag() = "base"
                init { log("ctor:" + this.name) }
                companion object { val seen = log("companion") }
            }
            @Suppress("mutakt") fun access$name(entry: String): String = try {
                val k = $name.valueOf(entry)
                k.name + "/" + k.ordinal + "/" + k.label + "/" + k.on + "/" + k.tag() + "/" + $name.values().size + "/" + $name.seen
            } catch (e: Throwable) { e.javaClass.name + "<" + e.cause?.javaClass?.name }
        """.trimIndent()
        val source = header + "\n" + enumSource("Kind")
        val edits = listOf("Neg" to "<=", "Bnd" to ">=")
        val variants = (0..2).flatMap { entry -> edits.map { (tag, op) -> Triple("Kind$tag$entry", entry, op) } }
        val oracle = source + "\n" + variants.joinToString("\n") { (name, entry, op) -> enumSource(name, mapOf(entry to op)) }
        val plain = compile(oracle, enabled = false)
        val catalog = File(dir, "mutants.tsv")
        val instrumented = compile(source, catalog, arguments = listOf("-Xverify-ir=error"))
        val mutants = MutantCatalog.read(catalog)

        val entryLines = listOf("PLAIN(", "EMPTY(", "BODY(").map { key -> source.lines().indexOfFirst { it.trim().startsWith(key) } + 1 }
        // 항목마다 같은 비교의 두 연산자가 한 번씩임. 이름·ordinal·생성 배열·companion에는 변이체가 없어 모두 여섯 개임.
        assertEquals(
            entryLines.map { listOf("NegateComparison", "ConditionalBoundary") },
            entryLines.map { line -> mutants.filter { it.line == line }.map { it.operator } },
        )
        assertEquals(6, mutants.size)

        // 첫 접근, 같은 항목의 두 번째 접근, 다른 항목, 초기화 흔적(`probe`·생성자·companion의 순서와 횟수)을 한데 봄.
        fun observe(base: ClassLoader, access: String, level: Int): List<Any?> =
            URLClassLoader((base as URLClassLoader).getURLs(), base.parent).use { loader ->
                loader.call("useLevel", level)
                listOf("PLAIN", "PLAIN", "EMPTY", "BODY").map { loader.call(access, it) } + loader.call("traceText")
            }
        for (level in listOf(0, 1, -1)) {
            val original = observe(plain, "accessKind", level)
            for (id in listOf(NO_MUTANT, ":other#1")) {
                activeMutant = id
                assertEquals(original, observe(instrumented, "accessKind", level), "$id level $level")
            }
            for (site in mutants) {
                activeMutant = site.id
                val tag = if (site.operator == "NegateComparison") "Neg" else "Bnd"
                val observed = observe(instrumented, "accessKind", level)
                assertEquals(observe(plain, "accessKind$tag${entryLines.indexOf(site.line)}", level), observed, "$site level $level")
                // 결과가 달라지는 경계에서는 변이가 실제로 보여야 함.
                if ((tag == "Neg" && level == 1) || (tag == "Bnd" && level == 0)) assertNotEquals(original, observed, "$site")
            }
        }
        // probe(1)이 던지면 첫 접근은 초기화 실패이고 이후 접근은 클래스를 쓸 수 없음.
        activeMutant = NO_MUTANT
        val failed = observe(instrumented, "accessKind", -1)
        assertEquals("java.lang.ExceptionInInitializerError<java.lang.IllegalStateException", failed[0])
        assertTrue((failed[1] as String).startsWith("java.lang.NoClassDefFoundError<"), "${failed[1]}")
        assertEquals("probe1;", failed.last())
    }

    @Test
    fun `entries share their static initializer budget but an entry body constructor counts apart`(@TempDir dir: File) {
        // 본문 없는 항목과 빈 `{}` 항목 501개의 인자는 `Pool`의 하나뿐인 `<clinit>`에서 계산되어 500번째까지만 변이함.
        // 메서드를 재정의한 BODY의 인자와 본문 초기값은 `Pool$BODY` 생성자에 들어가 따로 한도를 받음.
        val source = buildString {
            appendLine("@Suppress(\"mutakt\") fun probe(n: Int) = n")
            appendLine("enum class Pool(val on: Boolean) {")
            for (i in 0..500) appendLine("    E$i(probe($i) > 0)${if (i % 2 == 1) " {}" else ""},")
            appendLine("    BODY(probe(1) > 0) { val inBody = probe(2) > 0 };")
            appendLine("}")
        }
        val catalog = File(dir, "mutants.tsv")
        val output = StringBuilder()
        compile(source, catalog, output = output)

        val lines = source.lines()
        val mutants = MutantCatalog.read(catalog)
        val perLine = mutants.groupBy { it.line }
        // E0~E499가 3~502행이고 E500은 503행임.
        assertEquals(List(500) { 2 }, (3..502).map { perLine[it]?.size })
        assertEquals(null, perLine[503])
        val body = perLine.getValue(504)
        assertEquals(1004, mutants.size)
        assertEquals(listOf(2, 2), body.groupBy { it.column }.toSortedMap().values.map { it.size })
        assertTrue(body.groupBy { it.column }.keys.min() < lines[503].indexOf("{") && body.maxOf { it.column } > lines[503].indexOf("{"), "$body")
        assertTrue("500 of 501 mutation points" in output, "$output")
    }

    @Test
    fun suppressingAnEnumEntryLeavesItsNeighborMutable(@TempDir dir: File) {
        val source = """
            @Suppress("mutakt") fun probe() = 0
            enum class Flag(val on: Boolean) {
                @Suppress("mutakt") SKIP(probe() > 0),
                KEEP(probe() > 0);
                init { check(probe() == 0) }
                class Nested
                @Suppress("mutakt") companion object { val hidden = probe() < 0 }
            }
        """.trimIndent()
        val catalog = File(dir, "enum.tsv")
        val loader = compile(source, catalog)
        val sites = MutantCatalog.read(catalog)
        assertEquals(setOf(4, 5), sites.map { it.line }.toSet())
        val skipped = File(dir, SCOPE_FILE_NAME).readLines().filter { it.startsWith("suppressed\t") }
        assertTrue(skipped.any { it.split('\t')[3] == "enum entry SKIP" }, skipped.toString())

        fun flags(classes: ClassLoader): List<Any?> {
            val type = classes.loadClass("Flag")
            return type.enumConstants.map { type.getMethod("getOn").invoke(it) }
        }
        val direct = compile(source.replace("KEEP(probe() >", "KEEP(probe() >="), enabled = false)
        activeMutant = sites.single { it.operator == "ConditionalBoundary" }.id
        assertEquals(listOf(false, true), flags(direct))
        assertEquals(flags(direct), flags(loader))
    }

    @Test
    fun anOversizedInlineGroupSkipsOnlyTheInitializerThatOwnsIt(@TempDir dir: File) {
        // All 501 copies of the first comparison share a source location and must stay together.
        val source = """
            @Suppress("mutakt") inline fun many(test: () -> Boolean): Boolean {
                ${"test(); ".repeat(500)}return test()
            }
            @Suppress("mutakt") fun value() = 2
            class Item(x: Int) {
                val on: Boolean
                val count: Int
                init {
                    on = many { x > 0 }
                    val offset = { n: Int -> n + 3 }
                    count = offset(x)
                }
                fun next(y: Int) = y + 1
            }
            enum class Option(val on: Boolean, val offset: (Int) -> Int) {
                FIRST(many { value() > 0 }, { n -> n + 7 }),
                LAST(value() < 0, { it })
            }
            @Suppress("mutakt") fun read(x: Int) = listOf(Item(x).on, Option.FIRST.on, Option.LAST.on,
                Item(x).next(x), Item(x).count, Option.FIRST.offset(x))
        """.trimIndent()
        val catalog = File(dir, "many.tsv")
        val loader = compile(source, catalog)
        val limits = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }.filter { it[0] == "size_limit" }
        assertEquals(2, limits.size, limits.toString())
        assertTrue(limits.all { it[4].startsWith("mutated=0;") }, limits.toString())
        val sites = MutantCatalog.read(catalog)
        val changes = sites.filter { it.operator == "ReplaceArithmetic" }.associateBy { site ->
            source.lines()[site.line - 1].substringAfter(" + ").first().digitToInt()
        }
        assertEquals(setOf(1, 3, 7), changes.keys)
        assertTrue(sites.all { " + " in source.lines()[it.line - 1] }, sites.toString())
        assertEquals(listOf(false, true, false, 0, 2, 6), loader.call("read", -1))
        for (selected in listOf(1, 3, 7)) {
            activeMutant = changes.getValue(selected).id
            val values = listOf(1, 3, 7).map { if (selected == it) 3 - it else 3 + it }
            assertEquals(listOf(true, true, false) + values, loader.call("read", 3))
        }
    }

    @Test
    fun enumInstanceEntryAndCompanionEachReportAnOversizedInitializerOnce(@TempDir dir: File) {
        val source = """
            @Suppress("mutakt") inline fun many(test: () -> Boolean): Boolean {
                ${"test(); ".repeat(500)}return test()
            }
            @Suppress("mutakt") fun value() = 2
            enum class Option {
                FIRST {
                    val specific = many { value() > 0 }
                    override fun enabled() = specific
                };
                abstract fun enabled(): Boolean
                val instance = many { value() > 0 }
                companion object { val shared = many { value() > 0 } }
                fun next(n: Int) = n + 1
            }
            @Suppress("mutakt") fun observe() = with(Option.FIRST) {
                listOf(enabled(), instance, Option.shared, next(3))
            }
        """.trimIndent()
        val catalog = File(dir, "initializers.tsv")
        val loader = compile(source, catalog)
        val limits = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }.filter { it[0] == "size_limit" }
        assertEquals(3, limits.size, limits.toString())
        assertTrue(limits.all { it[4].startsWith("mutated=0;") }, limits.toString())
        assertEquals(1, limits.count { it[3] == "static initializers of Option" })
        assertEquals(1, limits.count { it[3] == "initializers of Option" })
        val sites = MutantCatalog.read(catalog)
        assertTrue(sites.none { "many {" in source.lines()[it.line - 1] }, sites.toString())
        assertEquals(listOf(true, true, true, 4), loader.call("observe"))
        activeMutant = sites.single { it.operator == "ReplaceArithmetic" }.id
        assertEquals(listOf(true, true, true, 2), loader.call("observe"))
    }

    @Test
    fun theEnumCompanionSharesTheStaticBudgetWithEntries(@TempDir dir: File) {
        // The entry takes the first point, leaving 499 slots for an indivisible group of 500.
        val source = """
            @Suppress("mutakt") inline fun many(test: () -> Boolean): Boolean {
                ${"test(); ".repeat(499)}return test()
            }
            @Suppress("mutakt") fun value() = 2
            enum class Option(val ready: Boolean) {
                FIRST(value() > 0);
                class Nested { val one = value() + 1 }
                companion object { val open = many { value() > 0 } }
            }
            @Suppress("mutakt") fun observe() = listOf(Option.open, Option.Nested().one)
        """.trimIndent()
        val catalog = File(dir, "companion.tsv")
        val loader = compile(source, catalog)
        val scope = File(dir, SCOPE_FILE_NAME).readLines()
        assertTrue(scope.any { it.startsWith("size_limit\t") && "static initializers of Option" in it }, scope.toString())
        val sites = MutantCatalog.read(catalog)
        assertEquals(setOf("FIRST(value() > 0);", "class Nested { val one = value() + 1 }"),
            sites.map { source.lines()[it.line - 1].trim() }.toSet())
        val site = sites.single { it.operator == "ReplaceArithmetic" }
        assertEquals(listOf(true, 3), loader.call("observe"))
        activeMutant = site.id
        assertEquals(listOf(true, 1), loader.call("observe"))
    }
}
