package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.UNDEFINED_OFFSET
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionReference
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrRichFunctionReference
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.expressions.impl.IrBlockImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrFunctionReferenceImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrReturnImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrReturnableBlockImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrTypeOperatorCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrWhenImpl
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.symbols.impl.IrReturnableBlockSymbolImpl
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext

/** An inlining plugin can leave a local return in the expression evaluated by a suspend return. */
class WrapSuspendResult : TestFileRegistrar() {
    override fun change(file: IrFile) {
        val function = file.declarations.filterIsInstance<IrSimpleFunction>().single()
        val outer = (function.body as IrBlockBody).statements.single() as IrReturn
        val result = outer.value
        val symbol = IrReturnableBlockSymbolImpl()
        val local = IrReturnImpl(result.startOffset, result.endOffset, outer.type, symbol, result)
        outer.value = IrReturnableBlockImpl(result.startOffset, result.endOffset, result.type, symbol, null, listOf(local))
    }
}

/** Simulate an earlier plugin wrapping an argument or a predicate without changing its value. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
class WrapArguments : TestFileRegistrar() {
    override fun change(file: IrFile) {
        for (function in file.declarations.filterIsInstance<IrSimpleFunction>()) {
            val visitor = Wrapper(function.name.asString())
            function.acceptVoid(visitor)
            check(visitor.count == 1)
        }
    }

    private class Wrapper(val name: String) : IrVisitorVoid() {
        lateinit var nothing: IrType
        var count = 0

        override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

        override fun visitReturn(expression: IrReturn) {
            nothing = expression.type
            super.visitReturn(expression)
        }

        override fun visitVariable(declaration: IrVariable) {
            if (declaration.name.asString() == "copy") {
                declaration.origin = IrDeclarationOrigin.IR_TEMPORARY_VARIABLE
                count++
            }
            super.visitVariable(declaration)
        }

        override fun visitCall(expression: IrCall) {
            super.visitCall(expression)
            if (name !in listOf("implicit", "returned", "fixed") || expression.symbol.owner.name.asString() != "enabled") return
            val input = expression.arguments.single()!!
            expression.arguments[0] = wrap(input)
            count++
        }

        override fun visitWhen(expression: IrWhen) {
            super.visitWhen(expression)
            if (name == "lost" && expression.origin == IrStatementOrigin.OROR) {
                val right = expression.branches.last()
                right.result = wrap(right.result)
                count++
            }
            if (expression.origin != IrStatementOrigin.IF) return
            val branch = expression.branches.first()
            if (name == "predicate") {
                branch.condition = wrap(branch.condition)
            } else if (name == "mixed") {
                val choice = branch.condition as? IrWhen ?: return
                if (choice.origin != IrStatementOrigin.IF) return
                val symbol = IrReturnableBlockSymbolImpl()
                val type = choice.type
                for (arm in choice.branches) {
                    val result = arm.result
                    arm.result = IrReturnImpl(result.startOffset, result.endOffset, nothing, symbol, result)
                }
                choice.type = nothing
                branch.condition = IrReturnableBlockImpl(choice.startOffset, choice.endOffset, type, symbol, null, listOf(choice))
            } else return
            count++
        }

        private fun wrap(input: IrExpression): IrExpression = with(input) {
            when (name) {
                "implicit" -> {
                    val block = IrBlockImpl(startOffset, endOffset, type, null, listOf(input))
                    IrTypeOperatorCallImpl(startOffset, endOffset, type, IrTypeOperator.IMPLICIT_CAST, type, block)
                }
                "returned", "predicate", "fixed", "lost" -> {
                    val symbol = IrReturnableBlockSymbolImpl()
                    val exit = IrReturnImpl(startOffset, endOffset, nothing, symbol, input)
                    IrReturnableBlockImpl(startOffset, endOffset, type, symbol, null, listOf(exit))
                }
                else -> error(name)
            }
        }
    }
}

/** An inliner can leave Unit blocks with no value expression, and flatten an if chain. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
class InlineStatements : TestFileRegistrar() {
    override fun change(file: IrFile) {
        val function = file.declarations.filterIsInstance<IrSimpleFunction>().single()
        val statements = (function.body as IrBlockBody).statements
        val unit = statements[0] as IrExpression
        val declaration = statements[1] as IrVariable
        statements[0] = IrReturnableBlockImpl(unit.startOffset, unit.endOffset, unit.type, IrReturnableBlockSymbolImpl(), null)
        statements[1] = IrReturnableBlockImpl(declaration.startOffset, declaration.endOffset, unit.type,
            IrReturnableBlockSymbolImpl(), null, listOf(declaration))
        val choice = statements[2] as IrWhen
        check(choice.branches.size == 3)
        choice.origin = IrStatementOrigin.IF
        // A folded if statement has no surviving arms.
        statements.add(0, IrWhenImpl(unit.startOffset, unit.endOffset, unit.type, IrStatementOrigin.IF))
    }
}

/** Generated keys can have no source location even when the rest of a switch does. */
class SyntheticFirstKey : TestFileRegistrar() {
    override fun change(file: IrFile) {
        val visitor = Visitor()
        file.acceptVoid(visitor)
        check(visitor.changed == 1)
    }

    private class Visitor : IrVisitorVoid() {
        var changed = 0
        override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

        override fun visitWhen(expression: IrWhen) {
            if (expression.origin == IrStatementOrigin.WHEN) {
                val key = expression.branches.first().condition as IrCall
                key.startOffset = UNDEFINED_OFFSET
                key.endOffset = UNDEFINED_OFFSET
                changed++
            }
            super.visitWhen(expression)
        }
    }
}

/** A preceding plugin can still supply a plain bound reference even when the frontend uses rich references. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
class PlainBoundReference : TestFileRegistrar() {
    override fun change(file: IrFile) {
        val visitor = Visitor()
        file.acceptVoid(visitor)
        check(visitor.count == 1)
    }

    private class Visitor : IrVisitorVoid() {
        var count = 0
        override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

        override fun visitCall(expression: IrCall) {
            if (expression.symbol.owner.name.asString() == "read") {
                val argument = expression.arguments.single()
                if (argument is IrRichFunctionReference) {
                    val target = checkNotNull(argument.reflectionTargetSymbol)
                    expression.arguments[0] = IrFunctionReferenceImpl(
                        argument.startOffset, argument.endOffset, argument.type, target, 0, target, argument.origin,
                    ).apply { arguments[0] = argument.boundValues.single() }
                }
                check(expression.arguments.single() is IrFunctionReference)
                count++
            }
            super.visitCall(expression)
        }
    }
}

class BoundReferenceTest {
    @Test
    fun `a suspending receiver of a plain bound reference must remain in its original return`(@TempDir dir: File) {
        val source = """
            class Box { fun get(): Int = 9 }
            suspend fun box(): Box = Box()
            fun read(cb: () -> Int) = cb()
            suspend fun ordinary(x: Boolean): Int = if (x) 3 else 2
            suspend fun derived(x: Boolean): Int = if (x) read(box()::get) else 2
        """.trimIndent()
        val catalog = File(dir, "sites.tsv")
        val code = compile(source, catalog, precedingPlugin = testFilePlugin(dir, PlainBoundReference::class.java))
        val lines = MutantCatalog.read(catalog).filter { it.operator == "ZeroReturn" }.map { it.line }
        assertEquals(listOf(4), lines.filter { it >= 4 })
        val caller = Continuation<Int>(EmptyCoroutineContext) { error("neither branch should suspend") }
        assertEquals(9, code.call("derived", true, caller))
        assertEquals(2, code.call("derived", false, caller))
    }
}

/** A preceding plugin lowers `if (a) true else b` to the same IR shape as a short-circuit disjunction. */
class LowerBooleanIf : TestFileRegistrar() {
    override fun change(file: IrFile) {
        val visitor = Visitor()
        file.acceptVoid(visitor)
        check(visitor.lowered == 1)
    }

    private class Visitor : IrVisitorVoid() {
        var lowered = 0
        override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)
        override fun visitWhen(expression: IrWhen) {
            if (expression.origin == IrStatementOrigin.IF) {
                expression.origin = IrStatementOrigin.OROR
                lowered++
            }
            super.visitWhen(expression)
        }
    }
}

class SourceLogicalOperatorTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    @Test
    fun missingSourceTextDoesNotTurnACommaIntoALogicalOperator(@TempDir dir: File) {
        val catalog = File(dir, "keys.tsv")
        val code = compile("""
            fun select(x: Int) = when (x) {
                1, 2 -> "match"
                else -> "miss"
            }
            fun compare(x: Int) = when {
                x == 1 || x == 2 -> "match"
                else -> "miss"
            }
        """.trimIndent(), catalog, precedingPlugin = testFilePlugin(dir, FileWithoutMetadata::class.java))

        // Without source text neither IR shape proves that the user wrote a logical operator.
        val sites = MutantCatalog.read(catalog)
        assertEquals(List(4) { "NegateEquality" }, sites.map { it.operator })
        for ((index, name) in listOf("select", "compare").withIndex()) {
            fun results() = (1..3).map { code.call(name, it) }
            activeMutant = NO_MUTANT
            assertEquals(listOf("match", "match", "miss"), results())
            activeMutant = sites[index * 2].id
            assertEquals(listOf("miss", "match", "match"), results())
        }
    }

    @Test
    fun `only an operator written outside comments is a logical mutation site`(@TempDir dir: File) {
        val source = """
            fun generated(x: Int) = when {
                (if (x == 1) true /* || */ else x == 2) -> 7
                x == 3 -> 8
                else -> 9
            }
            fun written(x: Int) = when {
                x == 1 /* || */ || x == 2 -> 7
                x == 3 -> 8
                else -> 9
            }
        """.trimIndent()
        val catalog = File(dir, "sites.tsv")
        val code = compile(source, catalog, precedingPlugin = testFilePlugin(dir, LowerBooleanIf::class.java))
        val sites = MutantCatalog.read(catalog).filter { it.operator == "ReplaceLogical" }
        assertEquals(listOf(7), sites.map { it.line })
        val inputs = listOf(1, 2, 3, 4)
        val expected = listOf(7, 7, 8, 9)
        for (name in listOf("generated", "written")) assertEquals(expected, inputs.map { code.call(name, it) })
        activeMutant = sites.single().id
        assertEquals(expected, inputs.map { code.call("generated", it) })
        assertEquals(listOf(9, 9, 8, 9), inputs.map { code.call("written", it) })
    }
}

class PluginInteropTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    @Test
    fun inlinedUnitStatementsDoNotHideSubsequentGuards(@TempDir dir: File) {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            fun pick(x: Any?, f: Boolean): Boolean {
                Unit
                val ignored = x
                when { x == null -> return false; x is Int -> return true; else -> Unit }
                return if (f || x is String) enabled(x) else false
            }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val original = compile(source, enabled = false)
        val edited = compile(source.replace("||", "&&"), enabled = false)
        val instrumented = compile(source, catalog, precedingPlugin = testFilePlugin(dir, InlineStatements::class.java))
        assertEquals(false, original.call("pick", "x", true))
        assertEquals(true, edited.call("pick", "x", true))
        for (x in listOf(null, 3, "x")) for (flag in listOf(false, true)) {
            assertEquals(original.call("pick", x, flag), instrumented.call("pick", x, flag))
        }
        assertEquals(emptyList<Int>(), MutantCatalog.read(catalog).filter { it.operator == "ReplaceLogical" }.map { it.line })
    }

    @Test
    fun aGeneratedComparisonDoesNotUseTheLastSourceMutationSlot(@TempDir dir: File) {
        // The return and 499 source comparisons exactly fill the per-method budget.
        val keys = (0..499).joinToString("\n") { "$it -> $it" }
        val source = "fun pick(n: Int) = when (n) {\n$keys\nelse -> -1\n}"
        val catalog = File(dir, "mutants.tsv")
        val output = StringBuilder()
        val loader = compile(source, catalog, output = output, precedingPlugin = testFilePlugin(dir, SyntheticFirstKey::class.java))
        assertFalse("partly mutated" in output, output.toString())
        val comparisons = MutantCatalog.read(catalog).filter { it.operator == "NegateEquality" }
        assertEquals((3..501).toList(), comparisons.map { it.line })
        assertEquals(0, loader.call("pick", 0))
        assertEquals(499, loader.call("pick", 499))
        activeMutant = comparisons.last().id
        assertEquals(0, loader.call("pick", 0))
        assertEquals(-1, loader.call("pick", 499))
        assertEquals(499, loader.call("pick", 500))
    }

    @Test
    fun introducedBlocksKeepArgumentOverloadDependencies(@TempDir dir: File) {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            fun implicit(x: Any?, f: Boolean) = if (f || x is String) enabled(x) else false
            fun returned(x: Any?, f: Boolean) = if (f || x is String) enabled(x) else false
            fun predicate(x: Any?, f: Boolean) = if (f || x is String) enabled(x) else false
            fun fixed(x: Any?, f: Boolean) = if (f || x is String) enabled(x as Any?) else true
            fun mixed(x: Any?, f: Boolean) = if (if (f) f || x is String else true) enabled(x) else true
            fun mutable(x: Any?, f: Boolean): Boolean { var copy: Any? = x; return if (f || x is String) enabled(copy) else true }
            fun lost(x: Any?, f: Boolean) = if (f || x !is String) false else enabled(x)
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val original = compile(source, enabled = false)
        val edited = compile(source.replace("||", "&&"), enabled = false)
        val instrumented = compile(source, catalog, precedingPlugin = testFilePlugin(dir, WrapArguments::class.java))
        val names = listOf("implicit", "returned", "predicate")
        for (name in names) {
            assertEquals(false, original.call(name, "input", true), name)
            assertEquals(true, edited.call(name, "input", true), name)
            assertEquals(false, instrumented.call(name, "input", true), name)
        }
        assertEquals(true, original.call("lost", "input", false))
        assertEquals(false, edited.call("lost", "input", false))
        assertEquals(true, instrumented.call("lost", "input", false))
        val logical = MutantCatalog.read(catalog).filter { it.operator == "ReplaceLogical" }
        assertEquals(listOf(5, 6, 7), logical.map { it.line })
        val skipped = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }
            .filter { it[0] == "smart_cast_skipped" && it[3] == "ReplaceLogical" }
        assertEquals(listOf("2", "3", "4", "8"), skipped.map { it[2] })
        for ((name, edit) in listOf("fixed", "mixed", "mutable").zip(logical)) {
            assertEquals(false, original.call(name, 3, true), name)
            assertEquals(true, edited.call(name, 3, true), name)
            for (x in listOf("x", 3, null)) for (flag in listOf(false, true)) {
                activeMutant = NO_MUTANT
                assertEquals(original.call(name, x, flag), instrumented.call(name, x, flag), name)
                activeMutant = edit.id
                assertEquals(edited.call(name, x, flag), instrumented.call(name, x, flag), name)
            }
        }
    }
}
