package dev.mutakt.compiler

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.declarations.addValueParameter
import org.jetbrains.kotlin.ir.builders.declarations.buildFun
import org.jetbrains.kotlin.ir.builders.irBlock
import org.jetbrains.kotlin.ir.builders.irBlockBody
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.builders.irIfThen
import org.jetbrains.kotlin.ir.builders.irReturn
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrTypeParameter
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.expressions.IrBreakContinue
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrCallableReference
import org.jetbrains.kotlin.ir.expressions.IrClassReference
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionAccessExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.expressions.IrGetObjectValue
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrLoop
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrReturnableBlock
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.expressions.impl.IrReturnImpl
import org.jetbrains.kotlin.ir.symbols.IrReturnTargetSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.IrTypeProjection
import org.jetbrains.kotlin.ir.types.classifierOrNull
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.isInlineParameter
import org.jetbrains.kotlin.ir.util.isNullable
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.load.java.JvmAnnotationNames

/** A successful suspend return may forward a raw boxed value and its caller's continuation unchanged. */
internal class SuspendReturn private constructor(
    val exclusion: String?, private val direct: Boolean = false, private val liftArguments: Boolean = false,
    val shareArguments: Boolean = false,
) {
    companion object {
        fun plan(value: IrExpression, target: IrSimpleFunction): SuspendReturn {
            val facts = Operand(value, target)
            if (!facts.suspends && !facts.declaresCode) return SuspendReturn(null, direct = true)
            // A copied closure has a different JVM identity. Evaluate the arguments once in their
            // original scope, including on the selected path, when their JVM representations allow it.
            if (facts.declaresCode) {
                if (value is IrCall && value.canShareArguments()) return SuspendReturn(null, shareArguments = true)
                return SuspendReturn("return operand contains a declaration that must keep its JVM identity")
            }
            if (!facts.needsCaller) return SuspendReturn(null)
            // The JVM evaluates call arguments before invoking the callee. A break or reified check in a
            // synchronous argument can therefore stay at its original site while the suspend call moves.
            if (value is IrCall && !value.usesReifiedOperation() &&
                value.arguments.filterNotNull().all {
                    val argument = Operand(it, target)
                    !argument.suspends && !argument.declaresCode && !argument.inlineParameter
                }) return SuspendReturn(null, liftArguments = true)
            return SuspendReturn("suspend return operand requires its enclosing inline or jump target")
        }
    }

    /** Build the selected path from the original operand. All other IDs still take the native return. */
    fun emit(
        context: IrPluginContext, builder: DeclarationIrBuilder, site: IrReturn, original: IrExpression,
        target: IrSimpleFunction, ids: Map<ReturnOperator, Int>, gate: IrBuilderWithScope.(Int) -> IrExpression,
    ): IrExpression = builder.irBlock(resultType = site.type) {
        fun leave(value: IrExpression) = IrReturnImpl(startOffset, endOffset, site.type, site.returnTargetSymbol, value)
        if (direct) {
            for ((operator, id) in ids) {
                val changed = irBlock {
                    +original.deepCopyWithSymbols(scope.getLocalDeclarationParent())
                    +leave(with(operator) { constant(target.returnType) })
                }
                +irIfThen(context.irBuiltIns.unitType, gate(id), changed)
            }
        } else {
            val helper = context.irFactory.buildFun {
                name = Name.identifier("\$mutaktReturn" + ids.values.first())
                origin = IrDeclarationOrigin.LOCAL_FUNCTION
                visibility = DescriptorVisibilities.LOCAL
                returnType = target.returnType
                isSuspend = true
            }.apply { parent = scope.getLocalDeclarationParent() }
            val helperBuilder = DeclarationIrBuilder(context, helper.symbol, site.startOffset, site.endOffset)
            val operand = original.deepCopyWithSymbols(helper)
            val callerArguments = mutableListOf<IrExpression>()
            if (liftArguments) {
                val call = operand as IrCall
                for ((index, argument) in (original as IrCall).arguments.withIndex()) {
                    if (argument == null) continue
                    val parameter = helper.addValueParameter("argument$index", argument.type)
                    call.arguments[index] = helperBuilder.irGet(parameter)
                    callerArguments += argument
                }
            }
            // Local declarations in the copy have their own backend identity and enclosing method.
            operand.acceptVoid(object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    element.attributeOwnerId = element
                    element.acceptChildrenVoid(this)
                }
                override fun visitReturn(expression: IrReturn) {
                    if (expression.returnTargetSymbol == target.symbol) expression.returnTargetSymbol = helper.symbol
                    super.visitReturn(expression)
                }
            })
            val replacement = helper.addValueParameter("replacement", target.returnType)
            helper.body = helperBuilder.irBlockBody {
                +operand
                +irReturn(irGet(replacement))
            }
            +helper
            for ((operator, id) in ids) {
                val call = irCall(helper).apply {
                    for ((index, argument) in callerArguments.withIndex()) {
                        this.arguments[index] = argument.deepCopyWithSymbols(scope.getLocalDeclarationParent())
                    }
                    this.arguments[callerArguments.size] = with(operator) { constant(target.returnType) }
                }
                +irIfThen(context.irBuiltIns.unitType, gate(id), leave(call))
            }
        }
        +site
    }
}

@OptIn(UnsafeDuringIrConstructionAPI::class)
private class Operand(value: IrExpression, target: IrSimpleFunction) : IrVisitorVoid() {
    // The suspension intrinsic inlines its literal callback directly into the caller. That wrapper has no
    // independent JVM identity. Declarations inside the callback still require their original scope.
    private val intrinsicCallback = (value as? IrCall)?.let { call ->
        if (call.symbol.owner.fqNameWhenAvailable?.asString() == "kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn") {
            (call.arguments.singleOrNull() as? IrFunctionExpression)?.function
        } else null
    }
    var suspends = false
    var declaresCode = false
    var inlineParameter = false
    private var reified = false
    private val loops = mutableSetOf<IrLoop>()
    private val jumps = mutableSetOf<IrLoop>()
    private val targets = mutableSetOf<IrReturnTargetSymbol>(target.symbol)
    private val returns = mutableSetOf<IrReturnTargetSymbol>()
    val needsCaller get() = inlineParameter || reified || !loops.containsAll(jumps) || !targets.containsAll(returns)

    init { value.acceptVoid(this) }
    override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)
    override fun visitFunction(declaration: IrFunction) {
        if (declaration !== intrinsicCallback) declaresCode = true
        targets += declaration.symbol
        super.visitFunction(declaration)
    }
    override fun visitClass(declaration: IrClass) {
        declaresCode = true
        super.visitClass(declaration)
    }
    override fun visitCallableReference(expression: IrCallableReference<*>) {
        declaresCode = true
        super.visitCallableReference(expression)
    }
    override fun visitFunctionAccess(expression: IrFunctionAccessExpression) {
        if ((expression.symbol.owner as? IrSimpleFunction)?.isSuspend == true) suspends = true
        if (expression.usesReifiedOperation()) reified = true
        super.visitFunctionAccess(expression)
    }
    override fun visitGetValue(expression: IrGetValue) {
        if ((expression.symbol.owner as? IrValueParameter)?.isInlineParameter() == true) {
            inlineParameter = true
            suspends = true
        }
    }
    override fun visitTypeOperator(expression: IrTypeOperatorCall) {
        if (expression.typeOperand.usesReifiedType()) reified = true
        super.visitTypeOperator(expression)
    }
    override fun visitClassReference(expression: IrClassReference) {
        if (expression.classType.usesReifiedType()) reified = true
    }
    override fun visitLoop(loop: IrLoop) { loops += loop; super.visitLoop(loop) }
    override fun visitBreakContinue(jump: IrBreakContinue) { jumps += jump.loop }
    override fun visitReturnableBlock(expression: IrReturnableBlock) {
        targets += expression.symbol
        super.visitReturnableBlock(expression)
    }
    override fun visitReturn(expression: IrReturn) {
        returns += expression.returnTargetSymbol
        super.visitReturn(expression)
    }
}

@OptIn(UnsafeDuringIrConstructionAPI::class)
private fun IrCall.canShareArguments(): Boolean {
    if (usesReifiedOperation()) return false
    return symbol.owner.parameters.zip(arguments).all { (parameter, argument) ->
        if (argument == null) return@all true
        if (parameter.isInlineParameter() ||
            ((argument as? IrGetValue)?.symbol?.owner as? IrValueParameter)?.isInlineParameter() == true) return@all false
        val type = argument.type
        if ((type.classifierOrNull?.owner as? IrClass)?.isValue == true || type.hasAnnotation(JvmAnnotationNames.ENHANCED_NULLABILITY_ANNOTATION)) return@all false
        // Writing a temporary must not add an unbox/checkcast that the original call avoided.
        fun sameRepresentation(other: IrType) = type.classifierOrNull == other.classifierOrNull && type.isNullable() == other.isNullable()
        sameRepresentation(parameter.type) || when (argument) {
            is IrConst, is IrConstructorCall, is IrFunctionExpression, is IrGetObjectValue -> true
            is IrCall -> !argument.symbol.owner.isSuspend && sameRepresentation(argument.symbol.owner.returnType) &&
                !argument.symbol.owner.returnType.hasAnnotation(JvmAnnotationNames.ENHANCED_NULLABILITY_ANNOTATION)
            else -> false
        }
    }
}

@OptIn(UnsafeDuringIrConstructionAPI::class)
private fun IrFunctionAccessExpression.usesReifiedOperation() =
    symbol.owner.typeParameters.any { it.isReified && typeArguments[it.index]?.usesReifiedType() == true }

@OptIn(UnsafeDuringIrConstructionAPI::class)
private fun IrType.usesReifiedType(): Boolean =
    (classifierOrNull?.owner as? IrTypeParameter)?.isReified == true ||
        (this as? IrSimpleType)?.arguments?.any { (it as? IrTypeProjection)?.type?.usesReifiedType() == true } == true
