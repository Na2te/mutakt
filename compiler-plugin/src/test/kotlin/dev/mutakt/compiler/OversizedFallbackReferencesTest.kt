package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URLClassLoader
import java.net.URLEncoder

/**
 * 변이로 너무 커진 메서드를 원본 바이트코드로 되돌릴 때, 원본 본문이 부르는 `big$lambda$1` 같은 번호 붙은 생성 멤버가 변이한
 * 클래스에서도 원본과 같은 코드인지 봄. 같으면 그대로 되돌리고, 번호가 밀리거나 같은 줄의 람다가 상수만 달라도, 부르는 람다가
 * 다시 부르는 람다가 달라져도, 변이 게이트를 품어 같다고 증명할 수 없어도 틀린 클래스를 내보내지 않고 컴파일을 멈춤. 목록 파일
 * 없이 돌려도 같음. 변이한 쪽 소스를 원본과 다르게 만들어 밀림을 일부러 일으킴.
 */
class OversizedFallbackReferencesTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    // 외부 inline 본문을 펼치면 원본은 약 60~62KB이고 변이를 넣으면 두 컴파일러 모두 65,535바이트를 넘음.
    // 9,000번이면 Kotlin 2.5가 일부 변이 메서드를 63,752바이트로 최적화해 복원 경로를 타지 않음.
    private fun library(repeats: Int) = """
        @Suppress("NOTHING_TO_INLINE")
        inline fun expanded(x: Int): Int {
            var total = 0
            ${"total += x\n            ".repeat(repeats)}
            return total
        }
    """.trimIndent()

    private fun big(lambdas: String, result: String) = """
        fun big(x: Int): String {
            var total = expanded(x)
            $lambdas
            ${(0 until 180).joinToString("\n            ") { "if (x < $it) total++" }}
            return $result
        }
    """.trimIndent()

    private val plain = big("""val first = { "first" + total }; val second = { "second" + total }""", """first() + "/" + second()""")

    private fun outputOf(loader: ClassLoader) = File((loader as URLClassLoader).urLs.single().toURI())

    private fun originalOption(original: File) =
        listOf("-P", "plugin:$PLUGIN_ID:original-classes=${URLEncoder.encode(original.path, Charsets.UTF_8)}")

    private class Built(val library: File, val original: ClassLoader, val originalDir: File)

    @Test
    fun `synthetic methods without a Kotlin declaration use the backend default`() {
        assertFalse(mandatoryOptimizationsOnly(null, "synthetic"))
    }

    @Test
    fun `oversized inline suspend bodies preserve the original entry point and inline copy`(@TempDir dir: File) {
        val source = """
            suspend inline fun big(x: Int): String {
                var total = expanded(x)
                ${(0 until 380).joinToString("\n                ") { "if (x < $it) total++" }}
                return total.toString()
            }
        """.trimIndent()
        val built = build(source, 7600)
        val output = StringBuilder()
        val loader = mutate(built, source, File(dir, "suspend.tsv"), output)
        fun entryPoints(classes: ClassLoader) = classes.loadClass("SourceKt").declaredMethods
            .filter { it.name == "big" || it.name == "big\$\$forInline" }
            .associate { method ->
                method.isAccessible = true
                method.name to method.invoke(null, 2, null)
            }
        val expected = entryPoints(built.original)
        assertEquals(setOf("big", "big\$\$forInline"), expected.keys)
        assertEquals(expected, entryPoints(loader))
        assertTrue("JVM method SourceKt.big" in output, output.toString())
    }

    private fun build(originalSource: String, repeats: Int = 9600): Built {
        val libraryDir = outputOf(compile(library(repeats), enabled = false))
        val original = compile(originalSource, enabled = false, additionalClasspath = listOf(libraryDir))
        return Built(libraryDir, original, outputOf(original))
    }

    private fun mutate(built: Built, source: String, catalog: File?, output: StringBuilder? = null) =
        compile(source, catalog, output = output, arguments = originalOption(built.originalDir), additionalClasspath = listOf(built.library))

    /** 되돌린 코드가 틀릴 수 있어 컴파일이 멈추는 경우의 메시지. 목록 파일은 만들어지지 않아야 함. */
    private fun refused(built: Built, source: String, dir: File, withCatalog: Boolean): String {
        val catalog = File(dir, "refused-${withCatalog}.tsv")
        val failure = assertThrows(IllegalStateException::class.java) { mutate(built, source, catalog.takeIf { withCatalog }) }
        assertFalse(catalog.exists(), "no catalog is published for the broken build")
        val message = failure.message.orEmpty()
        assertTrue("restored from the original bytecode" in message, message)
        return message
    }

    @Test
    fun `a restored method with the same lambdas is kept with or without a catalog`(@TempDir dir: File) {
        val source = "\n\n" + plain
        val built = build(source)
        val expected = built.original.call("big", 2)
        val output = StringBuilder()
        val withCatalog = mutate(built, source, File(dir, "same.tsv"), output)
        assertTrue("JVM method SourceKt.big(I)Ljava/lang/String; left unmutated" in output, "$output")
        val fallback = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }.single { it[0] == "bytecode_fallback" }
        assertEquals("3", fallback[2])
        assertEquals("SourceKt.big(I)Ljava/lang/String;", fallback[3])
        assertEquals(expected, withCatalog.call("big", 2))
        activeMutant = ":other#1"
        assertEquals(expected, withCatalog.call("big", 2))
        activeMutant = NO_MUTANT
        assertEquals(expected, mutate(built, source, null).call("big", 2))
    }

    @Test
    fun `an oversized caller refuses an unsafe local object and can be suppressed on its own`(@TempDir dir: File) {
        val header = "fun report(x: Int) = x + 1\n"
        val callback = """
            val offset = object : (Int) -> Int {
                override fun invoke(n: Int) = if (n == 3 && n < 5 || n > 7) n + 5 else 2
            }
        """.trimIndent()
        val body = big(callback, "(offset(x) + total).toString()")
        val source = header + body
        val built = build(source)
        val failure = refused(built, source, dir, withCatalog = true)
        assertTrue("the restored code would not run the same source" in failure, failure)

        val excluded = header + "@Suppress(\"mutakt\")\n" + body
        val catalog = File(dir, "suppressed.tsv")
        val loader = mutate(built, excluded, catalog)
        for (value in listOf(0, 3, 8)) assertEquals(built.original.call("big", value), loader.call("big", value))
        val edit = MutantCatalog.read(catalog).single { it.line == 1 && it.operator == "ReplaceArithmetic" }
        activeMutant = edit.id
        assertEquals(3, loader.call("report", 4))
        assertEquals(built.original.call("big", 2), loader.call("big", 2))
    }

    @Test
    fun `a shifted lambda number stops the build with or without a catalog`(@TempDir dir: File) {
        val built = build(plain)
        val shifted = big("""val extra = { "extra" + total }; val first = { "first" + total }; val second = { "second" + total }""",
            """first() + "/" + second() + extra()""")
        for (withCatalog in listOf(true, false)) {
            assertTrue("big\$lambda\$" in refused(built, shifted, dir, withCatalog))
        }
    }

    @Test
    fun `two lambdas on one line that differ only by a constant or an opcode are told apart`(@TempDir dir: File) {
        val pair = { a: String, b: String -> big("val pair = Pair({ total.coerceAtMost($a) }, { total.coerceAtMost($b) })", "pair.first().toString() + pair.second()") }
        val built = build(pair("1", "2"))
        assertTrue("restored from the original bytecode" in refused(built, pair("2", "1"), dir, withCatalog = true))
        val opcode = big("val pair = Pair({ total.coerceAtLeast(1) }, { total.coerceAtMost(2) })", "pair.first().toString() + pair.second()")
        assertTrue("different code" in refused(built, opcode, dir, withCatalog = false))
    }

    @Test
    fun `a lambda that calls another lambda is checked down to the called one`(@TempDir dir: File) {
        val nested = { inner: String -> big("""val outer = { val inner = { "$inner" + total }; inner() }""", "outer()") }
        val built = build(nested("inner"))
        // 바깥 람다의 코드는 같고 안쪽 람다만 달라도 멈춤.
        assertTrue("different code" in refused(built, nested("INNER"), dir, withCatalog = true))
        assertEquals(built.original.call("big", 2), mutate(built, nested("inner"), null).call("big", 2))
    }

    @Test
    fun `a named local class and a when mapping holder are checked even though their names carry no number`(@TempDir dir: File) {
        val local = { body: String -> big("class Local { fun m() = \"$body\" + total }", "Local().m()") }
        val built = build(local("local"))
        assertEquals(built.original.call("big", 2), mutate(built, local("local"), null).call("big", 2))
        assertTrue("SourceKt\$big\$Local" in refused(built, local("other"), dir, withCatalog = true))

        // `when` 갈래 순서가 바뀌면 `\$EnumSwitchMapping\$0` 초기화가 달라지고, 되돌린 switch가 엉뚱한 갈래로 감.
        val mapping = { first: String, second: String ->
            "enum class Color { A, B }\n" + big("val pick = when (Color.values()[x % 2]) { Color.$first -> \"a\"; Color.$second -> \"b\" }", "pick")
        }
        val whens = build(mapping("A", "B"))
        assertEquals(whens.original.call("big", 2), mutate(whens, mapping("A", "B"), null).call("big", 2))
        assertTrue("WhenMappings" in refused(whens, mapping("B", "A"), dir, withCatalog = false))
    }

    @Test
    fun `a restored method still needs its synthetic field when the name has no dollar sign`(@TempDir dir: File) {
        checkMissingMember(dir, "field SourceKt.cache") { field ->
            "@field:JvmSynthetic @JvmField val $field = StringBuilder(\"cached\").toString()\n" +
                "@JvmField val unrelated: String = \"unused\"\n" + big("", "$field + total")
        }
    }

    @Test
    fun inheritedSyntheticMethodMustMatchTheOriginal(@TempDir dir: File) {
        fun source(value: String) = """
            open class Parent {
                @JvmSynthetic @Suppress("mutakt") fun cached() = "$value"
            }
            class Child : Parent()
        """.trimIndent() + "\n" + big("", "Child().cached() + total")
        val original = source("first")
        val built = build(original)
        val restored = mutate(built, original, File(dir, "same.tsv"))
        assertEquals(built.original.call("big", 2), restored.call("big", 2))
        val message = refused(built, source("second"), dir, withCatalog = true)
        assertTrue("Parent.cached" in message, message)
    }

    @Test
    fun `a restored method requires the synthetic method it calls`(@TempDir dir: File) {
        checkMissingMember(dir, "method SourceKt.cache()Ljava/lang/String;") { name ->
            "@JvmSynthetic fun $name(): String = \"cached\"\n" + big("", "$name() + total")
        }
    }

    private fun checkMissingMember(dir: File, member: String, source: (String) -> String) {
        val original = source("cache")
        val built = build(original)
        val restored = mutate(built, original, File(dir, "same.tsv"))
        assertEquals(built.original.call("big", 2), restored.call("big", 2))
        val message = refused(built, source("replacement"), dir, withCatalog = true)
        assertTrue(member in message, message)
    }

    @Test
    fun `a lambda whose mutants reduce to the original with the gates off keeps its live mutants`(@TempDir dir: File) {
        val source = big("val a = { y: Int -> y > x }", "listOf(1, 2, 3).count(a).toString()")
        val built = build(source)
        val expected = built.original.call("big", 2)
        val catalog = File(dir, "nested.tsv")
        val output = StringBuilder()
        val loader = mutate(built, source, catalog, output)
        assertTrue("JVM method SourceKt.big(I)Ljava/lang/String; left unmutated" in output, "$output")

        // 일반·무관한 번호는 원본과 같고, 람다 안 변이체 둘은 목록에 남아 켜면 실제로 결과가 바뀜.
        assertEquals(expected, loader.call("big", 2))
        activeMutant = ":other#1"
        assertEquals(expected, loader.call("big", 2))
        val line = source.lines().indexOfFirst { "val a = " in it } + 1
        val nested = MutantCatalog.read(catalog).filter { it.line == line }
        assertEquals(listOf("ConditionalBoundary", "NegateComparison"), nested.map { it.operator }.sorted())
        for (mutant in nested) {
            activeMutant = mutant.id
            assertTrue(expected != loader.call("big", 2), "${mutant.operator} changes the restored method's result")
        }
    }

    @Test
    fun `a lambda whose mutants do not reduce to the original still stops the build`(@TempDir dir: File) {
        // 안쪽 람다만 달라서, 게이트를 꺼도 원본과 같은 코드가 되지 않음.
        val lambda = { limit: Int -> big("val a = { y: Int -> y > x + $limit }", "listOf(1, 2, 3).count(a).toString()") }
        val built = build(lambda(0))
        assertTrue("different code" in refused(built, lambda(1), dir, withCatalog = true))
    }
}
