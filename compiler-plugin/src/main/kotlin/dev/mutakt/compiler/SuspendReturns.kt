package dev.mutakt.compiler

import org.jetbrains.kotlin.GeneratedDeclarationKey
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.declarations.addValueParameter
import org.jetbrains.kotlin.ir.builders.declarations.buildClass
import org.jetbrains.kotlin.ir.builders.declarations.buildFun
import org.jetbrains.kotlin.ir.builders.irBlock
import org.jetbrains.kotlin.ir.builders.irBlockBody
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.builders.irIfThen
import org.jetbrains.kotlin.ir.builders.irReturn
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrDeclaration
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrDeclarationParent
import org.jetbrains.kotlin.ir.declarations.IrDeclarationWithVisibility
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrTypeParameter
import org.jetbrains.kotlin.ir.declarations.IrTypeParametersContainer
import org.jetbrains.kotlin.ir.declarations.IrValueDeclaration
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrBreakContinue
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrCallableReference
import org.jetbrains.kotlin.ir.expressions.IrClassReference
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFieldAccessExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionAccessExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.expressions.IrGetObjectValue
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrLoop
import org.jetbrains.kotlin.ir.expressions.IrMemberAccessExpression
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrReturnableBlock
import org.jetbrains.kotlin.ir.expressions.IrSetValue
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.expressions.IrValueAccessExpression
import org.jetbrains.kotlin.ir.expressions.impl.IrGetValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrReturnImpl
import org.jetbrains.kotlin.ir.irAttribute
import org.jetbrains.kotlin.ir.symbols.IrReturnTargetSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.IrTypeProjection
import org.jetbrains.kotlin.ir.types.classifierOrNull
import org.jetbrains.kotlin.ir.types.defaultType
import org.jetbrains.kotlin.ir.util.IrTypeParameterRemapper
import org.jetbrains.kotlin.ir.util.copyTypeParameters
import org.jetbrains.kotlin.ir.util.createThisReceiverParameter
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.getAnnotation
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.util.isInlineParameter
import org.jetbrains.kotlin.ir.util.isLocal
import org.jetbrains.kotlin.ir.util.isNullable
import org.jetbrains.kotlin.ir.util.isReifiedTypeParameter
import org.jetbrains.kotlin.ir.util.remapTypes
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid
import org.jetbrains.kotlin.load.java.JvmAnnotationNames
import org.jetbrains.kotlin.load.kotlin.JvmPackagePartSource
import org.jetbrains.kotlin.load.kotlin.PackagePartClassUtils
import org.jetbrains.kotlin.load.kotlin.VirtualFileKotlinClass
import org.jetbrains.kotlin.metadata.deserialization.TypeTable
import org.jetbrains.kotlin.metadata.jvm.deserialization.JvmProtoBufUtil
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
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
import java.io.File
import java.io.IOException

/** A successful suspend return may forward a raw boxed value and its caller's continuation unchanged. */
internal class SuspendReturn private constructor(
    val exclusion: String?, val synchronous: Boolean = false, private val liftArguments: Boolean = false,
    val shareArguments: Boolean = false, val preserveSuspensionMarker: Boolean = false,
) {
    companion object {
        @OptIn(UnsafeDuringIrConstructionAPI::class)
        fun plan(value: IrExpression, target: IrSimpleFunction): SuspendReturn {
            val facts = Operand(value, target)
            if (!facts.suspends) return SuspendReturn(null, synchronous = true)
            val inlineBody = (value as? IrCall)?.inlineBody(target)
            if (inlineBody == InlineBody.IMMEDIATE) return SuspendReturn(null, synchronous = true, preserveSuspensionMarker = true)
            // Share the actual receiver and arguments before selecting the helper. An inline call in
            // an argument can introduce a class even if its declaration is in another module.
            if (value is IrCall && (!value.symbol.owner.isInline || inlineBody == InlineBody.FORWARDER) && value.canShareArguments()) {
                return SuspendReturn(value.holderProblem(whole = false), shareArguments = true)
            }
            if (facts.inlineExpansion) {
                return SuspendReturn("suspend return would copy an inline expansion outside its original scope")
            }
            if (facts.declaresCode) {
                return SuspendReturn("return operand contains a declaration that must keep its JVM identity")
            }
            if (!facts.needsCaller) return SuspendReturn(value.holderProblem(whole = true))
            // The JVM evaluates call arguments before invoking the callee. A break or reified check in a
            // synchronous argument can therefore stay at its original site while the suspend call moves.
            if (value is IrCall && !value.usesReifiedOperation() &&
                value.arguments.filterNotNull().all {
                    val argument = Operand(it, target)
                    !argument.suspends && !argument.declaresCode && !argument.inlineParameter
                }) return SuspendReturn(value.holderProblem(whole = false), liftArguments = true)
            return SuspendReturn("suspend return operand requires its enclosing inline or jump target")
        }
    }

    /**
     * 고른 번호의 길을 원래 피연산자로 만듦. 다른 번호는 모두 원래 반환을 탐.
     *
     * 도우미는 [holder]의 static 함수라 사용자 클래스에 멤버나 클래스가 늘지 않음. 피연산자 밖의 값은 원래 자리에서 읽어 넘김.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    fun emit(
        context: IrPluginContext, builder: DeclarationIrBuilder, site: IrReturn, original: IrExpression,
        target: IrSimpleFunction, ids: Map<ReturnOperator, Int>, holder: SuspendReturnHolder,
        gate: IrBuilderWithScope.(Int) -> IrExpression,
    ): IrExpression = builder.irBlock(resultType = site.type) {
        fun leave(value: IrExpression) = IrReturnImpl(startOffset, endOffset, site.type, site.returnTargetSymbol, value)
        val helper = holder.function(target)
        val typeParameters = target.typeParametersInScope()
        helper.copyTypeParameters(typeParameters).forEach { it.isReified = false }
        val helperBuilder = DeclarationIrBuilder(context, helper.symbol, site.startOffset, site.endOffset)
        var operand = original.deepCopyWithSymbols(helper)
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
        val outside = operand.valuesFromOutside() - helper.parameters.toSet()
        val received = outside.withIndex().associate { (index, value) -> value to helper.addValueParameter("value$index", value.type) }
        operand = operand.transform(object : IrElementTransformerVoid() {
            override fun visitGetValue(expression: IrGetValue): IrExpression {
                val parameter = received[expression.symbol.owner] ?: return expression
                return IrGetValueImpl(expression.startOffset, expression.endOffset, parameter.type, parameter.symbol)
            }
        }, null)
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
        helper.remapTypes(IrTypeParameterRemapper(typeParameters.zip(helper.typeParameters).toMap()))
        for ((operator, id) in ids) {
            val call = irCall(helper.symbol, target.returnType).apply {
                for ((index, parameter) in typeParameters.withIndex()) typeArguments[index] = parameter.defaultType
                var index = 0
                for (argument in callerArguments) arguments[index++] = argument.deepCopyWithSymbols(scope.getLocalDeclarationParent())
                for (value in outside) arguments[index++] = irGet(value)
                arguments[index] = with(operator) { constant(target.returnType) }
            }
            +irIfThen(context.irBuiltIns.unitType, gate(id), leave(call))
        }
        +site
    }
}

/**
 * 파일 하나의 suspend 반환 도우미를 담는 최상위 클래스 `<파일 클래스>$mutakt`.
 *
 * 같은 패키지의 public 클래스라 다른 모듈에 펼쳐진 public inline 본문에서도 부를 수 있음. 이름에 변이체 번호가 없어
 * 앞에 변이체가 늘어도 그대로임. 도우미가 없으면 만들지 않음.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class SuspendReturnHolder(private val context: IrPluginContext, private val file: IrFile) {
    private var holder: IrClass? = null
    private val counts = mutableMapOf<String, Int>()

    /** [target] 이름과 그 이름의 몇 번째 도우미인지로 이름 지은 public static suspend 함수. */
    fun function(target: IrSimpleFunction): IrSimpleFunction {
        val owner = holder ?: context.irFactory.buildClass {
            name = Name.identifier(file.partClassName() + HOLDER_SUFFIX)
            origin = HOLDER_ORIGIN
            visibility = DescriptorVisibilities.PUBLIC
        }.apply {
            parent = file
            createThisReceiverParameter()
            superTypes = listOf(context.irBuiltIns.anyType)
            holder = this
        }
        val base = target.name.asStringStripSpecialMarkers()
        val index = counts.getOrDefault(base, 0).also { counts[base] = it + 1 }
        return context.irFactory.buildFun {
            name = Name.identifier("$base\$mutakt$index")
            origin = HOLDER_ORIGIN
            visibility = DescriptorVisibilities.PUBLIC
            returnType = target.returnType
            isSuspend = true
        }.apply {
            parent = owner
            owner.declarations += this
        }
    }

    /** 파일을 다 바꾼 뒤 부름. 변환기가 도우미를 다시 방문하지 않게 함. */
    fun attach() {
        holder?.let { file.declarations += it }
    }
}

private const val HOLDER_SUFFIX = "\$mutakt"

private object MutaktHolderKey : GeneratedDeclarationKey()

private val HOLDER_ORIGIN = IrDeclarationOrigin.GeneratedByPlugin(MutaktHolderKey)
private val JVM_NAME = FqName("kotlin.jvm.JvmName")
private val JVM_MULTIFILE_CLASS = FqName("kotlin.jvm.JvmMultifileClass")

/** 이 파일의 최상위 선언이 들어가는 JVM 클래스의 짧은 이름. `@JvmMultifileClass`면 파일마다 다른 부분 클래스 이름임. */
private fun IrFile.partClassName(): String {
    val part = PackagePartClassUtils.getFilePartShortName(File(fileEntry.name).name)
    val jvmName = (getAnnotation(JVM_NAME)?.arguments?.firstOrNull() as? IrConst)?.value as? String ?: return part
    return if (hasAnnotation(JVM_MULTIFILE_CLASS)) "${jvmName}__$part" else jvmName
}

/** [this]에서 보이는 타입 매개변수. 바깥 것부터임. 중첩 클래스는 inner나 지역 클래스일 때만 바깥 것을 봄. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
private fun IrSimpleFunction.typeParametersInScope(): List<IrTypeParameter> {
    val scopes = mutableListOf<IrTypeParametersContainer>()
    var current: IrDeclarationParent? = this
    while (current is IrDeclaration) {
        if (current is IrTypeParametersContainer) scopes += current
        if (current is IrClass && !current.isInner && !current.isLocal) break
        current = current.parent
    }
    return scopes.asReversed().flatMap { it.typeParameters }
}

/** [this] 밖에서 선언한 값. 처음 읽는 순서임. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
private fun IrElement.valuesFromOutside(): List<IrValueDeclaration> {
    val declared = mutableSetOf<IrValueDeclaration>()
    val used = linkedSetOf<IrValueDeclaration>()
    acceptVoid(object : IrVisitorVoid() {
        override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)
        override fun visitVariable(declaration: IrVariable) {
            declared += declaration
            super.visitVariable(declaration)
        }
        override fun visitValueParameter(declaration: IrValueParameter) {
            declared += declaration
            super.visitValueParameter(declaration)
        }
        override fun visitGetValue(expression: IrGetValue) {
            used += expression.symbol.owner
        }
    })
    return used.filter { it !in declared }
}

/**
 * 도우미 클래스로 옮긴 코드가 사용자 클래스에 접근자를 더하거나 다른 값을 읽게 되면 그 이유.
 * [whole]이 거짓이면 인자는 원래 자리에 남아 호출 자체만 봄.
 *
 * private·protected·지역 함수와 `super` 호출, 필드는 다른 클래스에서 부르면 Kotlin이 `access$` 멤버를 만듦.
 * 지역 클래스 타입은 그 함수 밖에 둘 수 없음. 바깥의 `var`는 원래 식이 읽기 전에 바뀔 수 있음.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
private fun IrExpression.holderProblem(whole: Boolean): String? {
    var problem: String? = null
    fun check(type: IrType?) {
        if (type?.mentionsLocalClass() == true) problem = "suspend return operand uses a local class outside its scope"
    }
    fun access(expression: IrMemberAccessExpression<*>) {
        val callee = expression.symbol.owner as? IrDeclarationWithVisibility
        val visible = callee?.visibility == DescriptorVisibilities.PUBLIC || callee?.visibility == DescriptorVisibilities.INTERNAL
        if (!visible || (callee as? IrDeclaration)?.isLocal == true || (expression as? IrCall)?.superQualifierSymbol != null) {
            problem = "suspend return operand calls a declaration that needs an accessor in its class"
        }
        for (argument in expression.typeArguments) check(argument)
    }
    if (!whole) {
        val call = this as IrCall
        access(call)
        for (argument in call.arguments) check(argument?.type)
        check(type)
    } else {
        val declared = mutableSetOf<IrValueDeclaration>()
        acceptVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)
            override fun visitExpression(expression: IrExpression) {
                check(expression.type)
                super.visitExpression(expression)
            }
            override fun visitMemberAccess(expression: IrMemberAccessExpression<*>) {
                access(expression)
                super.visitMemberAccess(expression)
            }
            override fun visitFieldAccess(expression: IrFieldAccessExpression) {
                problem = "suspend return operand accesses a field that needs an accessor in its class"
            }
            override fun visitTypeOperator(expression: IrTypeOperatorCall) {
                check(expression.typeOperand)
                super.visitTypeOperator(expression)
            }
            override fun visitClassReference(expression: IrClassReference) {
                check(expression.classType)
                super.visitClassReference(expression)
            }
            override fun visitVariable(declaration: IrVariable) {
                declared += declaration
                super.visitVariable(declaration)
            }
            override fun visitValueParameter(declaration: IrValueParameter) {
                declared += declaration
                super.visitValueParameter(declaration)
            }
            override fun visitValueAccess(expression: IrValueAccessExpression) {
                val value = expression.symbol.owner
                if (value !in declared && (expression is IrSetValue || (value as? IrVariable)?.isVar == true)) {
                    problem = "suspend return operand reads a variable that can change before the call"
                }
                super.visitValueAccess(expression)
            }
        })
    }
    return problem
}

/** Walk explicit type arguments only. A star projection does not refer to a type in the caller. */
private fun IrType.anySimpleType(matches: (IrSimpleType) -> Boolean): Boolean {
    if (this !is IrSimpleType) return false
    return matches(this) || arguments.any { it is IrTypeProjection && it.type.anySimpleType(matches) }
}

@OptIn(UnsafeDuringIrConstructionAPI::class)
private fun IrType.mentionsLocalClass() = anySimpleType { (it.classifier.owner as? IrClass)?.isLocal == true }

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

internal enum class InlineBody { IMMEDIATE, FORWARDER, UNKNOWN }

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
    return classifySuspendBody(methods, signature.name, continuationSlot)
}

/** Both JVM entry points can be used by callers. Only classify them together, using
 * fresh method nodes because the forwarding check removes compiler stack trace wrappers. */
internal fun classifySuspendBody(methods: List<MethodNode>, name: String, continuationSlot: Int): InlineBody? {
    if (methods.none { it.name == name }) return null
    if (methods.any { it.access and Opcodes.ACC_STATIC == 0 || it.instructions.size() == 0 ||
            it.instructions.any { op -> op is MethodInsnNode && "NON_LOCAL_RETURN" in op.owner } }) return null
    if (methods.all { method -> method.instructions.none { it.usesContinuation(continuationSlot) } }) return InlineBody.IMMEDIATE
    return InlineBody.FORWARDER.takeIf { methods.all { it.isSuspendForwarder(continuationSlot) } }
}

/** Kotlin 2.5 can wrap the continuation for an asynchronous stack trace in the regular method.
 * Elide only this exact helper between the slot load and a tail delegate in our analysis copy.
 * The inline template and the remaining instructions must still independently pass all checks. */
internal fun MethodNode.isSuspendForwarder(slot: Int): Boolean {
    if (!tryCatchBlocks.isNullOrEmpty()) return false
    for (op in instructions.toArray()) {
        if (op !is MethodInsnNode || op.opcode != Opcodes.INVOKESTATIC ||
            op.owner != "kotlin/coroutines/jvm/internal/TailCallAsyncStackTraceEntryKt" ||
            op.name != "wrapContinuation" ||
            op.desc != "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;I[Ljava/lang/Object;Lkotlin/coroutines/Continuation;)Lkotlin/coroutines/Continuation;"
        ) continue
        // The wrapper must be adjacent on both sides. After removing it, the delegate check
        // in isForwardingInstruction verifies ALOAD and the exact continuation slot.
        if (op.previous !is VarInsnNode || !op.next.isSuspendDelegate()) return false
        instructions.remove(op)
    }
    return instructions.all { it.isForwardingInstruction(slot) }
}

private fun AbstractInsnNode.usesContinuation(slot: Int): Boolean = when (this) {
    is VarInsnNode -> `var` == slot && opcode == Opcodes.ALOAD
    is MethodInsnNode -> owner == "kotlin/jvm/internal/InlineMarker" ||
        (name == "getCOROUTINE_SUSPENDED" && !isSelectorMarker()) || "Lkotlin/coroutines/Continuation;" in desc
    else -> false
}

// An instrumented producer can pass the marker as the fourth argument of the erased selector.
// The selector compares identities. The caller's continuation never enters that operation.
private fun MethodInsnNode.isSelectorMarker(): Boolean {
    val selector = next as? MethodInsnNode ?: return false
    return opcode == Opcodes.INVOKESTATIC && owner == "kotlin/coroutines/intrinsics/IntrinsicsKt" &&
        desc == "()Ljava/lang/Object;" && selector.opcode == Opcodes.INVOKESTATIC &&
        selector.owner == "dev/mutakt/runtime/MutantSwitch" && selector.name == "selectSuspendResultKeepingMarker" &&
        selector.desc == "(Ljava/lang/Object;ZLjava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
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
                // The delegate itself checks the return following this marker, even at the end of the template.
                Opcodes.ICONST_1 -> previous.previous.isSuspendDelegate()
                else -> false
            }
            owner == "kotlin/jvm/internal/Intrinsics" && name == "reifiedOperationMarker" -> {
                // The inliner expects an operation id followed by the literal type parameter name.
                if (opcode != Opcodes.INVOKESTATIC || desc != "(ILjava/lang/String;)V" ||
                    (previous as? LdcInsnNode)?.cst !is String) return false
                val kind = previous.previous?.opcode
                (kind == Opcodes.ICONST_3 && next?.opcode == Opcodes.INSTANCEOF ||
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
// mutakt가 만든 도우미 클래스는 '$'가 있어도 파일마다 하나인 최상위 클래스임.
private fun String.isStableClassReference() =
    ('$' !in this || endsWith(HOLDER_SUFFIX) && '$' !in removeSuffix(HOLDER_SUFFIX) && '(' !in this && ';' !in this) &&
        !contains("kotlin/coroutines/intrinsics/CoroutineSingletons")

private fun AbstractInsnNode?.isSuspendDelegate() = this is MethodInsnNode && (
    opcode == Opcodes.INVOKESTATIC && desc.endsWith("Lkotlin/coroutines/Continuation;)Ljava/lang/Object;") ||
        opcode == Opcodes.INVOKEINTERFACE && owner == "kotlin/jvm/functions/Function1" && name == "invoke" && desc == "(Ljava/lang/Object;)Ljava/lang/Object;"
)

private fun AbstractInsnNode?.isInlineMarker() = this is MethodInsnNode && opcode == Opcodes.INVOKESTATIC &&
    owner == "kotlin/jvm/internal/InlineMarker" && name == "mark" && desc == "(I)V"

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
internal fun IrType.usesReifiedType() = anySimpleType { it.isReifiedTypeParameter }
