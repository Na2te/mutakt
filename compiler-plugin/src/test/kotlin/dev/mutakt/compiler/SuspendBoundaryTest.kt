package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.jetbrains.kotlin.ir.types.impl.IrDynamicTypeImpl
import org.jetbrains.kotlin.types.Variance
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URLClassLoader
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext

class SuspendBoundaryTest {
    private object Caller : Continuation<Any?> {
        override val context = EmptyCoroutineContext
        override fun resumeWith(result: Result<Any?>) = error("unexpected suspension")
    }

    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    @Test
    fun `a type without a classifier does not refer to an enclosing reified parameter`() {
        val dynamic = IrDynamicTypeImpl(emptyList(), Variance.INVARIANT)
        assertFalse(dynamic.usesReifiedType())
    }

    @Test
    fun `suspend return checks keep the enclosing jump and declarations while allowing a nullable default`(@TempDir dir: File) {
        val source = """
            @Suppress("mutakt") suspend fun name(): String? = "name"
            @Suppress("mutakt") suspend fun size(x: Any) = x.toString().length
            @Suppress("mutakt") suspend fun readId() = 11
            suspend fun choose(x: Int?) = x ?: readId()
            suspend fun stop(): Int {
                while (true) return size(name() ?: break)
                return 0
            }
            suspend fun local(): Any? {
                class Local
                suspend fun make() = Local()
                return make()
            }
            suspend fun nested(): Any? {
                return object { suspend fun id() = readId() }
            }
            suspend inline fun read(block: suspend () -> Int): Int = block()
            @Suppress("mutakt") suspend fun observe() = listOf(choose(null), choose(3), stop(), read { 8 })
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val ignored = File(dir, SCOPE_FILE_NAME).readLines().filter { it.startsWith("suspend_return\t") }
            .map { it.split('\t') }.associate { it[2].toInt() to it[4] }
        assertEquals(setOf(6, 12, 15, 17), ignored.keys)
        assertTrue("jump target" in ignored.getValue(6))
        assertTrue("local class" in ignored.getValue(12))
        assertTrue("JVM identity" in ignored.getValue(15))
        assertTrue("enclosing inline" in ignored.getValue(17))
        val candidates = MutantCatalog.read(catalog).filter { it.operator == "ZeroReturn" || it.operator == "NullReturn" }
        assertFalse(candidates.any { it.line in ignored.keys && it.operator == "NullReturn" })
        assertEquals(listOf(11, 3, 4, 8), loader.call("observe", Caller))
        activeMutant = candidates.single { it.line == 4 && it.operator == "ZeroReturn" }.id
        assertEquals(listOf(0, 0, 4, 8), loader.call("observe", Caller))
    }

    @Test
    fun `suspend returns using local types or private calls stay in their original scope`(@TempDir dir: File) {
        val source = """
            @Suppress("mutakt") suspend fun read(value: Any) = if (value is Boolean) 11 else 12
            @Suppress("mutakt") suspend fun <T> count() = 13
            @Suppress("mutakt") private fun raw(): Any = "ok"
            @Suppress("mutakt") private suspend fun load(): Any = 14
            private val cached: Int? = null
            suspend fun localType(): Int {
                class Token
                return count<Token>()
            }
            suspend fun localValue(enabled: Boolean): Int {
                class Token
                val token = Token()
                return if (enabled) read(token) else -1
            }
            suspend fun typeCheck(create: Boolean): Int {
                class Token
                val value: Any = if (create) Token() else "other"
                return if (value is Token) read(true) else -1
            }
            suspend fun castInput(enabled: Boolean): Int = if (enabled) read(raw() as String) else -1
            suspend fun castResult(): Int = load() as Int
            suspend fun fallback(): Int = cached ?: read("default")
            suspend fun ordinary(value: Any): Int = read(value) + 1
            @Suppress("mutakt") suspend fun observe() =
                listOf(localType(), localValue(true), typeCheck(true), castInput(true), castResult(), fallback(), ordinary(1))
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val sites = MutantCatalog.read(catalog).filter { it.operator == "ZeroReturn" }
        val lines = source.lines()
        val ignored = File(dir, SCOPE_FILE_NAME).readLines().filter { it.startsWith("suspend_return\t") }
        fun line(part: String) = lines.indexOfFirst { part in it } + 1
        val skipped = listOf("count<Token>", "read(token)", "value is Token", "fun castInput", "fun castResult", "fun fallback")
        assertEquals(skipped.map(::line), ignored.map { it.split('\t')[2].toInt() }.sorted(), ignored.toString())
        assertEquals(listOf(line("fun ordinary")), sites.map { it.line })
        assertEquals(listOf(13, 12, 11, 12, 14, 12, 13), loader.call("observe", Caller))
        activeMutant = sites.single().id
        assertEquals(listOf(13, 12, 11, 12, 14, 12, 0), loader.call("observe", Caller))
    }

    @Test
    fun `an inherited suspend call stays in the caller while an internal delegate can move`(@TempDir dir: File) {
        val source = """
            @Suppress("mutakt") internal suspend fun fetch(value: Int) = value
            open class Parent {
                @Suppress("mutakt") open suspend fun fetch(value: Int) = 17
            }
            class Child : Parent() {
                @Suppress("mutakt") override suspend fun fetch(value: Int) = 27
                suspend fun direct(value: Int): Int = super.fetch(value)
            }
            suspend fun internalCall(value: Int): Int = fetch(value)
            suspend fun nested(value: Int): Int {
                class Nested {
                    suspend fun read(n: Int): Int = fetch(n)
                }
                return Nested().read(value)
            }
            @Suppress("mutakt") suspend fun read() = listOf(Child().direct(7), internalCall(8), nested(9))
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val plain = compile(source, enabled = false)
        val loader = compile(source, catalog)
        val ignored = File(dir, SCOPE_FILE_NAME).readLines().filter { it.startsWith("suspend_return\t") }
        val lines = source.lines()
        fun line(fragment: String) = lines.indexOfFirst { fragment in it } + 1
        val sites = MutantCatalog.read(catalog).filter { it.operator == "ZeroReturn" }
        assertEquals(listOf(line("super.fetch"), line("Nested().read")), ignored.map { it.split('\t')[2].toInt() }.sorted())
        assertTrue(ignored.single { it.split('\t')[2].toInt() == line("super.fetch") }.contains("needs an accessor"))
        assertEquals(listOf(line("internalCall(value"), line("read(n:")), sites.map { it.line }.sorted())
        val expected = listOf(17, 8, 9)
        assertEquals(expected, plain.call("read", Caller))
        assertEquals(expected, loader.call("read", Caller))
        for ((index, site) in sites.sortedBy { it.line }.withIndex()) {
            activeMutant = site.id
            assertEquals(expected.toMutableList().apply { set(index + 1, 0) }, loader.call("read", Caller))
        }
    }

    @Test
    fun externalInlineReturnsIgnoreUnrelatedMethodsWithTheSameSignature(@TempDir dir: File) {
        val library = compile("""
            package lib
            import kotlin.coroutines.*
            suspend inline fun quick(x: Int): Int = x
            suspend fun slow(x: Int): Int = suspendCoroutine { it.resume(x + 1) }
            suspend inline fun first(): Int = slow(0)
        """.trimIndent(), enabled = false) as URLClassLoader
        val source = """
            import lib.*
            suspend fun direct(x: Int) = quick(x)
            suspend fun forwarded() = first()
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val classpath = listOf(File(library.urLs.single().toURI()))
        val measured = compile(source, catalog, additionalClasspath = classpath) as URLClassLoader
        val loader = URLClassLoader(measured.urLs, library)
        val sites = MutantCatalog.read(catalog).filter { it.operator == "ZeroReturn" }
        assertEquals(7, loader.call("direct", 7, Caller))
        assertEquals(1, loader.call("forwarded", Caller))
        activeMutant = sites.single { it.line == 2 }.id
        assertEquals(0, loader.call("direct", 7, Caller))
        assertEquals(1, loader.call("forwarded", Caller))
        activeMutant = sites.single { it.line == 3 }.id
        assertEquals(7, loader.call("direct", 7, Caller))
        assertEquals(0, loader.call("forwarded", Caller))
    }

    @Test
    fun `an overloaded external inline name cannot prove which suspend body will run`(@TempDir dir: File) {
        val library = compile("""
            package lib
            suspend inline fun pick(x: Int): Int = x
            suspend inline fun pick(x: String): Int = x.length
            suspend inline fun count(x: String): Int = x.length
            suspend inline fun apply(block: () -> Int): Int = block()
        """.trimIndent(), enabled = false) as URLClassLoader
        val source = """
            import lib.*
            suspend fun overloaded(x: String): Int = pick(x)
            suspend fun single(x: String): Int = count(x)
            suspend fun reference(x: String): Int {
                fun length() = x.length
                return apply(::length)
            }
            suspend fun literal(x: String): Int = apply { x.length }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val classpath = listOf(File(library.urLs.single().toURI()))
        val measured = compile(source, catalog, additionalClasspath = classpath) as URLClassLoader
        val loader = URLClassLoader(measured.urLs, library)
        val ignored = File(dir, SCOPE_FILE_NAME).readLines().filter { it.startsWith("suspend_return\t") }
        assertEquals(2, ignored.size, ignored.toString())
        val sites = MutantCatalog.read(catalog).filter { it.operator == "ZeroReturn" }
        for (name in listOf("overloaded", "reference", "single", "literal")) {
            activeMutant = NO_MUTANT
            assertEquals(5, loader.call(name, "hello", Caller))
            val site = sites.singleOrNull { "fun $name(" in source.lines()[it.line - 1] }
            if (name == "overloaded" || name == "reference") {
                assertEquals(null, site)
                val expression = if (name == "reference") "return apply" else "pick(x)"
                val line = source.lines().indexOfFirst { expression in it } + 1
                assertTrue(ignored.any { it.split('\t')[2].toInt() == line && "inline expansion" in it }, ignored.toString())
            } else {
                activeMutant = checkNotNull(site) { name }.id
                assertEquals(0, loader.call(name, "hello", Caller))
            }
        }
    }
}
