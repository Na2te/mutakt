package dev.mutakt.compiler

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.irAttribute
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.declarations.addValueParameter
import org.jetbrains.kotlin.ir.builders.declarations.addTypeParameter
import org.jetbrains.kotlin.ir.builders.declarations.buildFun
import org.jetbrains.kotlin.ir.builders.irBlock
import org.jetbrains.kotlin.ir.builders.irBlockBody
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irEqeqeq
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.builders.irIfThen
import org.jetbrains.kotlin.ir.builders.irIfThenElse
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
import org.jetbrains.kotlin.ir.types.defaultType
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.file
import org.jetbrains.kotlin.ir.util.isInlineParameter
import org.jetbrains.kotlin.ir.util.isNullable
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.load.java.JvmAnnotationNames
import org.jetbrains.kotlin.load.kotlin.JvmPackagePartSource
import org.jetbrains.kotlin.load.kotlin.VirtualFileKotlinClass
import org.jetbrains.kotlin.metadata.deserialization.TypeTable
import org.jetbrains.kotlin.metadata.jvm.deserialization.JvmProtoBufUtil
import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.ClassVisitor
import org.jetbrains.org.objectweb.asm.MethodVisitor
import org.jetbrains.org.objectweb.asm.Opcodes
import org.jetbrains.org.objectweb.asm.Type
import org.jetbrains.org.objectweb.asm.tree.AbstractInsnNode
import org.jetbrains.org.objectweb.asm.tree.FieldInsnNode
import org.jetbrains.org.objectweb.asm.tree.IincInsnNode
import org.jetbrains.org.objectweb.asm.tree.InsnNode
import org.jetbrains.org.objectweb.asm.tree.IntInsnNode
import org.jetbrains.org.objectweb.asm.tree.JumpInsnNode
import org.jetbrains.org.objectweb.asm.tree.LdcInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodNode
import org.jetbrains.org.objectweb.asm.tree.TypeInsnNode
import org.jetbrains.org.objectweb.asm.tree.VarInsnNode
import java.io.IOException

/** A successful suspend return may forward a raw boxed value and its caller's continuation unchanged. */
internal class SuspendReturn private constructor(
    val exclusion: String?, val synchronous: Boolean = false, private val liftArguments: Boolean = false,
    val shareArguments: Boolean = false, private val guardMarker: Boolean = false,
) {
    companion object {
        @OptIn(UnsafeDuringIrConstructionAPI::class)
        fun plan(value: IrExpression, target: IrSimpleFunction): SuspendReturn {
            val facts = Operand(value, target)
            if (!facts.suspends) return SuspendReturn(null, synchronous = true)
            val inlineBody = (value as? IrCall)?.inlineBody(target)
            if (inlineBody == InlineBody.IMMEDIATE) return SuspendReturn(null, guardMarker = true)
            // Share the actual receiver and arguments before selecting the helper. An inline call in
            // an argument can introduce a class even if its declaration is in another module.
            if (value is IrCall && (!value.symbol.owner.isInline || inlineBody == InlineBody.FORWARDER) && value.canShareArguments()) {
                return SuspendReturn(null, shareArguments = true)
            }
            if (facts.inlineExpansion) {
                return SuspendReturn("suspend return would copy an inline expansion outside its original scope")
            }
            if (facts.declaresCode) {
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
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    fun emit(
        context: IrPluginContext, builder: DeclarationIrBuilder, site: IrReturn, original: IrExpression,
        target: IrSimpleFunction, ids: Map<ReturnOperator, Int>, gate: IrBuilderWithScope.(Int) -> IrExpression,
    ): IrExpression = builder.irBlock(resultType = site.type) {
        if (guardMarker) {
            // A nominally synchronous suspend inline can forward an erased Object, including the
            // suspension marker. Keep that marker and the original box in the same erased JVM slot.
            val marker = context.finderForSource(target.file).findProperties(CallableId(FqName("kotlin.coroutines.intrinsics"), Name.identifier("COROUTINE_SUSPENDED")))
                .single().owner.getter!!
            val select = context.irFactory.buildFun {
                name = Name.identifier("\$mutaktSelect" + ids.values.first())
                origin = IrDeclarationOrigin.LOCAL_FUNCTION
                visibility = DescriptorVisibilities.LOCAL
            }.apply {
                parent = scope.getLocalDeclarationParent()
                val type = addTypeParameter("T", context.irBuiltIns.anyNType).defaultType
                returnType = type
                val value = addValueParameter("value", type)
                val active = addValueParameter("active", context.irBuiltIns.booleanType)
                val replacement = addValueParameter("replacement", type)
                body = DeclarationIrBuilder(context, symbol).irBlockBody {
                    +irIfThen(context.irBuiltIns.unitType, irEqeqeq(irGet(value), irCall(marker)), irReturn(irGet(value)))
                    +irReturn(irIfThenElse(type, irGet(active), irGet(replacement), irGet(value)))
                }
            }
            +select
            site.value = ids.entries.fold(site.value) { value, (operator, id) ->
                irCall(select.symbol, type = target.returnType).apply {
                    typeArguments[0] = target.returnType
                    arguments[0] = value
                    arguments[1] = gate(id)
                    arguments[2] = with(operator) { constant(target.returnType) }
                }
            }
            +site
            return@irBlock
        }
        fun leave(value: IrExpression) = IrReturnImpl(startOffset, endOffset, site.type, site.returnTargetSymbol, value)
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
        +site
    }
}

@OptIn(UnsafeDuringIrConstructionAPI::class)
private class Operand(value: IrElement, target: IrSimpleFunction) : IrVisitorVoid() {
    // The suspension intrinsic inlines its literal callback directly into the caller. That wrapper has no
    // independent JVM identity. Declarations inside the callback still require their original scope.
    private val intrinsicCall = (value as? IrCall)?.takeIf { call ->
        call.symbol.owner.fqNameWhenAvailable?.asString() == "kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn"
    }
    private val intrinsicCallback = (intrinsicCall?.arguments?.singleOrNull() as? IrFunctionExpression)?.function
    var suspends = false
    var declaresCode = false
    var inlineExpansion = false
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
        val function = expression.symbol.owner as? IrSimpleFunction
        if (function?.isSuspend == true) suspends = true
        if (function?.isInline == true && expression !== intrinsicCall) {
            // These standard extensions only pass a Result to resumeWith. Their arguments (and any
            // user inline expansions inside them) are still visited.
            val name = function.fqNameWhenAvailable?.asString()
            if (name != "kotlin.coroutines.resume" && name != "kotlin.coroutines.resumeWithException") inlineExpansion = true
        }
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

private enum class InlineBody { IMMEDIATE, FORWARDER, UNKNOWN }

private var IrSimpleFunction.cachedBinaryBody: InlineBody? by irAttribute(copyByDefault = false)

/** A suspend inline call can use the single synchronous evaluation if its body and the code
 * substituted for its arguments cannot suspend. An inline parameter typed () -> Int can suspend. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
private fun IrCall.inlineBody(target: IrSimpleFunction): InlineBody? {
    val function = symbol.owner
    if (!function.isInline || !function.isSuspend || arguments.any { it == null }) return null
    val body = if (function.origin == IrDeclarationOrigin.DEFINED) {
        val facts = Operand(function.body ?: return null, target)
        if (facts.suspends || facts.inlineExpansion) return null
        InlineBody.IMMEDIATE
    } else {
        function.cachedBinaryBody ?: (function.binaryInlineBody() ?: InlineBody.UNKNOWN).also { function.cachedBinaryBody = it }
    }
    if (body == InlineBody.IMMEDIATE) {
        for ((parameter, argument) in function.parameters.zip(arguments)) {
            val facts = Operand(argument!!, target)
            if (facts.suspends || parameter.isInlineParameter() && (argument !is IrFunctionExpression || facts.inlineExpansion)) return null
        }
    }
    return body
}

/** Only inspect a resolved top-level JVM function with an unambiguous Kotlin metadata signature.
 * Check both the regular method and its inline template. Kotlin uses suspension markers in
 * templates and may supply the real continuation only when inlining into the caller. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
private fun IrSimpleFunction.binaryInlineBody(): InlineBody? {
    val binary = (containerSource as? JvmPackagePartSource)?.knownJvmBinaryClass as? VirtualFileKotlinClass ?: return null
    if (fqNameWhenAvailable?.parent() != binary.classId.packageFqName) return null
    // The backend can replace a built-in stub with an intrinsic instead of inlining its bytecode.
    if (binary.classId.packageFqName.startsWith(Name.identifier("kotlin"))) return null
    val header = binary.classHeader
    val (names, pkg) = JvmProtoBufUtil.readPackageDataFrom(header.data ?: return null, header.strings ?: return null)
    val proto = pkg.functionList.singleOrNull { names.getString(it.name) == name.asString() } ?: return null
    val signature = JvmProtoBufUtil.getJvmMethodSignature(proto, names, TypeTable(pkg.typeTable)) ?: return null
    val types = Type.getArgumentTypes(signature.desc)
    if (types.lastOrNull()?.descriptor != "Lkotlin/coroutines/Continuation;") return null
    val continuationSlot = types.dropLast(1).sumOf { it.size }
    val bytes = try { binary.file.contentsToByteArray() } catch (_: IOException) { return null }
    val methods = mutableListOf<MethodNode>()
    ClassReader(bytes).accept(object : ClassVisitor(Opcodes.ASM9) {
        override fun visitMethod(access: Int, name: String, desc: String, generic: String?, exceptions: Array<out String>?): MethodVisitor? {
            if (desc != signature.desc || (name != signature.name && name != signature.name + "\$\$forInline")) return null
            return MethodNode(Opcodes.ASM9, access, name, desc, generic, exceptions).also(methods::add)
        }
    }, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
    if (methods.none { it.name == signature.name }) return null
    if (methods.any { it.access and Opcodes.ACC_STATIC == 0 || it.instructions.size() == 0 ||
            it.instructions.any { op -> op is MethodInsnNode && "NON_LOCAL_RETURN" in op.owner } }) return null
    if (methods.all { method -> method.instructions.none { it.usesContinuation(continuationSlot) } }) return InlineBody.IMMEDIATE
    return InlineBody.FORWARDER.takeIf { methods.all { m -> m.tryCatchBlocks.isNullOrEmpty() && m.instructions.all { it.isForwardingInstruction(continuationSlot) } } }
}

private fun AbstractInsnNode.usesContinuation(slot: Int): Boolean = when (this) {
    is VarInsnNode -> `var` == slot && opcode == Opcodes.ALOAD
    is MethodInsnNode -> owner == "kotlin/jvm/internal/InlineMarker" ||
        name == "getCOROUTINE_SUSPENDED" || "Lkotlin/coroutines/Continuation;" in desc
    else -> false
}

/** Check the actual inline template. Each continuation load must reach a tail delegate, and every
 * return must receive its result directly. Labels inside either sequence may be jump targets. */
private fun AbstractInsnNode.isForwardingInstruction(slot: Int): Boolean {
    if (opcode < 0) return true
    if (this is VarInsnNode && `var` == slot) return opcode == Opcodes.ALOAD && followingMarker(Opcodes.ICONST_0).isSuspendDelegate()
    if (opcode == Opcodes.ARETURN) return precedingMarker(Opcodes.ICONST_1).isSuspendDelegate()
    return when (this) {
        is LdcInsnNode -> when (val value = cst) {
            is String, is Number -> true
            is Type -> value.sort == Type.OBJECT && value.internalName.isStableClassReference()
            else -> false // bootstrap handles and constant-dynamic sites
        }
        is TypeInsnNode -> desc.isStableClassReference()
        is FieldInsnNode -> owner.isStableClassReference() && desc.isStableClassReference()
        is MethodInsnNode -> when {
            !owner.isStableClassReference() || !desc.isStableClassReference() -> false
            isSuspendDelegate() -> {
                val load = precedingMarker(Opcodes.ICONST_0) as? VarInsnNode
                load?.opcode == Opcodes.ALOAD && load.`var` == slot && followingMarker(Opcodes.ICONST_1)?.opcode == Opcodes.ARETURN
            }
            owner == "kotlin/jvm/internal/InlineMarker" -> isInlineMarker() && when (previous?.opcode) {
                Opcodes.ICONST_0 -> next.isSuspendDelegate()
                Opcodes.ICONST_1 -> previous.previous.isSuspendDelegate() && next?.opcode == Opcodes.ARETURN
                else -> false
            }
            owner == "kotlin/jvm/internal/Intrinsics" && name == "reifiedOperationMarker" -> {
                val kind = previous?.previous?.opcode
                desc == "(ILjava/lang/String;)V" && (kind == Opcodes.ICONST_3 && next?.opcode == Opcodes.INSTANCEOF ||
                    kind == Opcodes.ICONST_4 && (next as? LdcInsnNode)?.cst == Type.getType("Ljava/lang/Object;"))
            }
            else -> name != "needClassReification" && name != "getCOROUTINE_SUSPENDED" &&
                "kotlin/coroutines/Continuation" !in desc && !owner.startsWith("kotlin/jvm/functions/")
        }
        // Bootstrap sites (including indy lambdas), switch tables and other unrecognized operands stay opaque.
        is InsnNode, is IntInsnNode, is IincInsnNode, is VarInsnNode, is JumpInsnNode ->
            opcode != Opcodes.JSR && opcode != Opcodes.RET
        else -> false
    }
}

// Anonymous/local classes, SAM wrappers, singleton lambda fields and enum mapping owners generated
// by Kotlin all have '$' in their binary name. Restrict references to top-level named classes.
private fun String.isStableClassReference() = '$' !in this && !contains("kotlin/coroutines/intrinsics/CoroutineSingletons")

private fun AbstractInsnNode?.isSuspendDelegate() = this is MethodInsnNode && (
    opcode == Opcodes.INVOKESTATIC && desc.endsWith("Lkotlin/coroutines/Continuation;)Ljava/lang/Object;") ||
        opcode == Opcodes.INVOKEINTERFACE && owner == "kotlin/jvm/functions/Function1" && name == "invoke" && desc == "(Ljava/lang/Object;)Ljava/lang/Object;"
)

private fun AbstractInsnNode?.isInlineMarker() = this is MethodInsnNode && owner == "kotlin/jvm/internal/InlineMarker" && name == "mark" && desc == "(I)V"

// Kotlin's template can surround the call with ICONST_0/1 and InlineMarker.mark. Keep jump labels visible.
private fun AbstractInsnNode.followingMarker(constant: Int): AbstractInsnNode? =
    if (next?.opcode == constant && next.next.isInlineMarker()) next.next.next else next

private fun AbstractInsnNode.precedingMarker(constant: Int): AbstractInsnNode? =
    if (previous.isInlineMarker() && previous.previous?.opcode == constant) previous.previous.previous else previous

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
