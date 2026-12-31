package dev.mutakt.compiler

import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.expressions.impl.IrGetFieldImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrTypeOperatorCallImpl
import org.jetbrains.kotlin.ir.symbols.IrFieldSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.ir.visitors.transformChildrenVoid
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** Lower a val to a direct JVM field and forward an adjacent setter's Unit result. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
class LowerAccessors : TestFileRegistrar() {
    override fun change(file: IrFile) {
        val owner = file.declarations.filterIsInstance<IrClass>().single()
        val property = owner.declarations.filterIsInstance<IrProperty>().single { it.name.asString() == "key" }
        val field = checkNotNull(property.backingField)
        field.correspondingPropertySymbol = null
        field.visibility = property.visibility
        owner.declarations[owner.declarations.indexOf(property)] = field
        val reads = DirectReads(checkNotNull(property.getter).symbol, field.symbol)
        file.transformChildrenVoid(reads)
        check(reads.count == 2)
        val pick = file.declarations.filterIsInstance<IrSimpleFunction>().single { it.name.asString() == "pick" }
        val statements = (pick.body as IrBlockBody).statements
        val setter = statements.removeAt(1) as IrCall
        check(setter.symbol.owner.correspondingPropertySymbol?.owner?.setter?.symbol == setter.symbol)
        val consume = statements[1] as IrCall
        consume.arguments[0] = setter
        // An earlier plugin can insert the conversion to Object before the source cast.
        val cast = consume.arguments[1] as IrTypeOperatorCall
        val value = cast.argument
        cast.argument = IrTypeOperatorCallImpl(value.startOffset, value.endOffset, cast.type,
            IrTypeOperator.IMPLICIT_CAST, cast.type, value)
    }

    private class DirectReads(val getter: IrSimpleFunctionSymbol, val field: IrFieldSymbol) : IrElementTransformerVoid() {
        var count = 0
        override fun visitCall(expression: IrCall): IrExpression {
            if (expression.symbol != getter) return super.visitCall(expression)
            count++
            return IrGetFieldImpl(expression.startOffset, expression.endOffset, field, expression.type,
                expression.arguments.single(), null, null)
        }
    }
}

class PropertyAccessInteropTest {
    @Test
    fun aLoweredFieldReadCanNarrowAnOverloadAndASetterStillRunsOnce(@TempDir dir: File) {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            class Box(val key: Any?) {
                var writes = 0
                var used = false
                    set(value) { writes++; field = value }
            }
            fun record(u: Unit, n: Any?) { check(n == 1) }
            fun pick(x: Any?, f: Boolean): Boolean {
                val box = Box(x)
                box.used = true
                record(Unit, 1 as Any?)
                check(box.writes == 1)
                return if (f || box.key is String) enabled(box.key) else box.used
            }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val original = compile(source, enabled = false)
        val edited = compile(source.replace("||", "&&"), enabled = false)
        val result = compile(source, catalog, precedingPlugin = testFilePlugin(dir, LowerAccessors::class.java))
        assertEquals(false, original.call("pick", "text", true))
        assertEquals(true, edited.call("pick", "text", true))
        for (input in listOf(null, "x", 7)) for (flag in listOf(true, false)) {
            assertEquals(original.call("pick", input, flag), result.call("pick", input, flag))
        }
        assertEquals(emptyList<Int>(), MutantCatalog.read(catalog).filter { it.operator == "ReplaceLogical" }.map { it.line })
        val skipped = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }
            .filter { it[0] == "smart_cast_skipped" && it[3] == "ReplaceLogical" }
        val line = source.lines().indexOfFirst { "||" in it } + 1
        assertEquals(listOf(line.toString()), skipped.map { it[2] })
    }
}
