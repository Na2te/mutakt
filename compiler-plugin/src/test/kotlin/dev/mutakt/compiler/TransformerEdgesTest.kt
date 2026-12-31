package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.jetbrains.kotlin.ir.UNDEFINED_OFFSET
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.impl.IrBlockImpl
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** Inspect the original expressions before instrumentation changes arguments into temporaries. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
class InspectSourceOperands : TestFileRegistrar() {
    override fun change(file: IrFile) {
        val functions = file.declarations.filterIsInstance<IrSimpleFunction>().associateBy { it.name.asString() }
        fun operands(name: String): Pair<Int, Int>? {
            val body = functions.getValue(name).body as IrBlockBody
            val value = (body.statements.single() as IrReturn).value
            return binarySourceOperands(value)?.let { (left, right) -> left.endOffset to right.startOffset }
        }
        for (name in listOf("constant", "choice", "noArgs", "firstMissing", "lastMissing")) {
            check(operands(name) == null) { name }
        }
        for (name in listOf("ordered", "logic", "sum")) {
            val (end, start) = checkNotNull(operands(name)) { name }
            check(end in 0 until start) { name }
        }
        // A preceding compiler plugin can wrap an argument in a block with no source range.
        val body = functions.getValue("generated").body as IrBlockBody
        val add = (body.statements.single() as IrReturn).value as IrCall
        val arg = checkNotNull(add.arguments[0])
        add.arguments[0] = IrBlockImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, arg.type, null, listOf(arg))
        check(operands("generated") == null)
    }
}

class TransformerEdgesTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    @Test
    fun `operator locations follow compareTo and do not borrow missing arguments`(@TempDir dir: File) {
        val source = """
            fun constant() = 1
            fun choice(x: Boolean) = if (x) 1 else 2
            fun noArgs() = constant()
            fun sum(a: Int = 1, b: Int = 2) = a + b
            fun firstMissing() = sum(b = 5)
            fun lastMissing() = sum(5)
            fun ordered(a: String, b: String) = a < b
            fun logic(a: Boolean, b: Boolean) = a || b
            fun generated(x: Int) = x + 9
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog, precedingPlugin = testFilePlugin(dir, InspectSourceOperands::class.java))
        val sites = MutantCatalog.read(catalog)
        for ((operator, token) in mapOf("ReplaceArithmetic" to "+", "NegateComparison" to "<", "ReplaceLogical" to "||")) {
            val site = sites.single { it.operator == operator && it.line != source.lines().size }
            assertEquals(source.lines()[site.line - 1].indexOf(token) + 1, site.column)
        }
        assertEquals(6, loader.call("firstMissing"))
        assertEquals(7, loader.call("lastMissing"))
        val arithmetic = sites.filter { it.operator == "ReplaceArithmetic" }.sortedBy { it.line }
        activeMutant = arithmetic.first().id
        assertEquals(-4, loader.call("firstMissing"))
        assertEquals(3, loader.call("lastMissing"))
        activeMutant = arithmetic.last().id
        assertEquals(-2, loader.call("generated", 7))
    }

    @Test
    fun `annotation arguments and defaults stay constant while runtime arguments can change`(@TempDir dir: File) {
        val source = """
            @file:Mark(2 + 3)
            @Target(AnnotationTarget.FILE, AnnotationTarget.FUNCTION, AnnotationTarget.CLASS)
            @Retention(AnnotationRetention.RUNTIME)
            annotation class Mark(val n: Int = 4 + 5, val flag: Boolean = true && false)
            @Mark(6 + 7, !false)
            class Box
            @Mark(8 + 9, 1 < 2)
            fun value(x: Int): Int = x + 10
            @Mark
            fun defaultValue() = Box()
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val methods = loader.loadClass("SourceKt")
        fun values(element: java.lang.reflect.AnnotatedElement): Pair<Int, Boolean> {
            val annotation = element.annotations.single { it.annotationClass.java.name == "Mark" }
            fun get(name: String) = annotation.annotationClass.java.getMethod(name).invoke(annotation)
            return (get("n") as Int) to (get("flag") as Boolean)
        }
        val sites = MutantCatalog.read(catalog)
        assertEquals(listOf("ReplaceArithmetic", "ZeroReturn"), sites.map { it.operator }.sorted())
        for (id in sites.map { it.id } + NO_MUTANT) {
            activeMutant = id
            assertEquals(5 to false, values(methods))
            assertEquals(13 to true, values(loader.loadClass("Box")))
            assertEquals(17 to true, values(methods.getMethod("value", Int::class.javaPrimitiveType)))
            assertEquals(9 to false, values(methods.getMethod("defaultValue")))
        }
        activeMutant = sites.single { it.operator == "ReplaceArithmetic" }.id
        assertEquals(-3, loader.call("value", 7))
    }

    @Test
    fun `suppression resolves constants and spread annotation arguments`(@TempDir dir: File) {
        val source = """
            const val RULE = "muta" + "kt"
            @Suppress(RULE) fun constant(x: Int) = x + 1
            @Suppress(*arrayOf("unused", RULE)) fun spread(x: Int) = x + 2
            @Suppress(names = ["unused", RULE]) fun named(x: Int) = x + 3
            @Suppress("unused") fun kept(x: Int) = x + 4
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val sites = MutantCatalog.read(catalog)
        assertEquals(listOf(5, 5), sites.map { it.line })
        activeMutant = sites.single { it.operator == "ReplaceArithmetic" }.id
        assertEquals(listOf(8, 9, 10, 3), listOf("constant", "spread", "named", "kept").map { loader.call(it, 7) })
    }

    @Test
    fun `a generic subject and runtime enum keys keep the comparison and argument order`(@TempDir dir: File) {
        val source = """
            enum class Key { FIRST, SECOND }
            val trace = StringBuilder()
            @Suppress("mutakt") fun key(value: Key?): Key? { trace.append("k"); return value }
            fun select(x: Key?, y: Key?) = when (x) {
                Key.FIRST -> 1
                key(y) -> 2
                null -> 3
                else -> 4
            }
            fun <T> same(x: T, y: T) = when (x) {
                y -> 5
                null -> 6
                else -> 7
            }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val plain = compile(source, enabled = false)
        val loader = compile(source, catalog)
        val sites = MutantCatalog.read(catalog)
        fun run(cl: ClassLoader, x: Int?, y: Int?): Pair<Any?, String> {
            val keys = cl.loadClass("Key").enumConstants
            val trace = cl.call("getTrace") as StringBuilder
            trace.clear()
            return cl.call("select", x?.let { keys[it] }, y?.let { keys[it] }) to trace.toString()
        }
        for (x in listOf(null, 0, 1)) for (y in listOf(null, 0, 1)) {
            assertEquals(run(plain, x, y), run(loader, x, y))
            assertEquals(plain.call("same", x, y), loader.call("same", x, y))
        }
        fun activate(line: String) {
            activeMutant = sites.single {
                it.operator == "NegateEquality" && line in source.lines()[it.line - 1]
            }.id
        }
        activate("key(y)")
        assertEquals(4 to "k", run(loader, 1, 1))
        assertEquals(1 to "", run(loader, 0, 1))
        assertEquals(2 to "k", run(loader, null, 1))
        activate("y -> 5")
        assertEquals(6, loader.call("same", null, null))
        assertEquals(5, loader.call("same", 1, 2))
    }
}
