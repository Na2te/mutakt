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
