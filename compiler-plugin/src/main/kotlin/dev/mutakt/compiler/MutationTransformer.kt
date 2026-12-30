package dev.mutakt.compiler

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageLocation
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.UNDEFINED_OFFSET
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.IrStatementsBuilder
import org.jetbrains.kotlin.ir.builders.irBlock
import org.jetbrains.kotlin.ir.builders.irBoolean
import org.jetbrains.kotlin.ir.builders.irBranch
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irElseBranch
import org.jetbrains.kotlin.ir.builders.irEquals
import org.jetbrains.kotlin.ir.builders.irFalse
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.builders.irIfThenElse
import org.jetbrains.kotlin.ir.builders.irInt
import org.jetbrains.kotlin.ir.builders.irSet
import org.jetbrains.kotlin.ir.builders.irString
import org.jetbrains.kotlin.ir.builders.irTemporary
import org.jetbrains.kotlin.ir.builders.irWhen
import org.jetbrains.kotlin.ir.declarations.IrAnnotationContainer
import org.jetbrains.kotlin.ir.declarations.IrAnonymousInitializer
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrConstructor
import org.jetbrains.kotlin.ir.declarations.IrDeclaration
import org.jetbrains.kotlin.ir.declarations.IrDeclarationBase
import org.jetbrains.kotlin.ir.declarations.IrDeclarationContainer
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrEnumEntry
import org.jetbrains.kotlin.ir.declarations.IrField
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrLocalDelegatedProperty
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrValueDeclaration
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.declarations.name
import org.jetbrains.kotlin.ir.expressions.IrBlock
import org.jetbrains.kotlin.ir.expressions.IrBranch
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionAccessExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.expressions.IrGetEnumValue
import org.jetbrains.kotlin.ir.expressions.IrGetField
import org.jetbrains.kotlin.ir.expressions.IrGetObjectValue
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrRichCallableReference
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrSetValue
import org.jetbrains.kotlin.ir.expressions.IrStringConcatenation
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.expressions.impl.IrTypeOperatorCallImpl
import org.jetbrains.kotlin.ir.expressions.IrVararg
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.IrSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classifierOrNull
import org.jetbrains.kotlin.ir.types.getClass
import org.jetbrains.kotlin.ir.types.isChar
import org.jetbrains.kotlin.ir.types.isClassWithFqName
import org.jetbrains.kotlin.ir.types.isDouble
import org.jetbrains.kotlin.ir.types.isFloat
import org.jetbrains.kotlin.ir.types.isInt
import org.jetbrains.kotlin.ir.types.isNullableAny
import org.jetbrains.kotlin.ir.types.isNullablePrimitiveType
import org.jetbrains.kotlin.ir.types.isNullableString
import org.jetbrains.kotlin.ir.types.isPrimitiveType
import org.jetbrains.kotlin.ir.types.isString
import org.jetbrains.kotlin.ir.types.isUInt
import org.jetbrains.kotlin.ir.types.isNothing
import org.jetbrains.kotlin.ir.types.makeNotNull
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.util.functions
import org.jetbrains.kotlin.ir.util.getAnnotation
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.util.implicitCastIfNeededTo
import org.jetbrains.kotlin.ir.util.isElseBranch
import org.jetbrains.kotlin.ir.util.isEnumClass
import org.jetbrains.kotlin.ir.util.isInlineParameter
import org.jetbrains.kotlin.ir.util.isNullConst
import org.jetbrains.kotlin.ir.util.isNullable
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid
import org.jetbrains.kotlin.load.java.JvmAnnotationNames
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.resolve.jvm.JAVA_METHOD_HANDLE_FQ_NAME
import org.jetbrains.kotlin.resolve.jvm.JAVA_VAR_HANDLE_FQ_NAME
import java.io.File

/** 런타임 모듈의 Java 클래스 `dev.mutakt.runtime.MutantSwitch`. 변이 지점마다 [GENERATED_GATE_NAME] 호출을 넣음. */
private val MUTANT_SWITCH = ClassId(FqName("dev.mutakt.runtime"), Name.identifier("MutantSwitch"))
private val COROUTINE_SUSPENDED = CallableId(FqName("kotlin.coroutines.intrinsics"), Name.identifier("COROUTINE_SUSPENDED"))
internal const val GENERATED_GATE_NAME = "isGeneratedMutantActive"
private const val SELECT_RESULT = "selectSuspendResult"
private const val SELECT_KEEPING_MARKER = "selectSuspendResultKeepingMarker"

/** 컴파일러가 상수로 계산해도 된다고 표시한 표준 라이브러리 연산(`Int.plus` 등)에 붙는 애너테이션. */
private val INTRINSIC_CONST_EVALUATION = FqName("kotlin.internal.IntrinsicConstEvaluation")

/** 줄·열을 연산자 자리로 적는 이항 연산자. */
private val BINARY_POINT_OPERATORS = listOf(NegateComparison, ConditionalBoundary, NegateEquality, ReplaceArithmetic, ReplaceLogical)
    .map { it.toString() }.toSet()

/** 사용자가 함수·클래스·파일을 변이에서 빼려고 `@Suppress("mutakt")`로 붙이는 애너테이션. */
private val SUPPRESS = FqName("kotlin.Suppress")

/** `object` 함수를 JVM static 메서드로도 내는 애너테이션. */
private val JVM_STATIC = FqName("kotlin.jvm.JvmStatic")

/**
 * 변이를 넣을 함수의 출처. 사용자가 직접 쓴 함수·지역 함수·람다만 해당함.
 *
 * data class의 `equals`·위임 멤버처럼 컴파일러가 만든 함수는 출처가 달라 걸러짐. 그런 코드의 변이체는
 * 어떤 테스트로도 잡을 수 없어 점수만 깎음.
 */
private val MUTABLE_ORIGINS = setOf(
    IrDeclarationOrigin.DEFINED,
    IrDeclarationOrigin.LOCAL_FUNCTION,
    IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA,
)

/**
 * JVM 메서드 하나가 될 코드에 넣는 변이 지점 수의 상한. 넘으면 그 코드는 앞에서부터 이만큼만 변이함.
 *
 * JVM은 메서드 하나의 바이트코드를 [MAX_METHOD_BYTES]까지만 받음. 넘으면 컴파일이 `Method too large`로 실패함. 변이 지점
 * 하나는 바이트코드를 많게는 [BYTES_PER_POINT]바이트쯤 늘려서 500개면 약 34KB임. 원래 코드가 나머지보다 크면 상한을 낮춤.
 */
private const val MAX_POINTS_PER_METHOD = 500

/** JVM 메서드 하나의 바이트코드 상한(64KB). */
private const val MAX_METHOD_BYTES = 65_535

/** 변이 지점 하나가 늘리는 바이트코드의 최댓값쯤. */
private const val BYTES_PER_POINT = 70

/**
 * 원래 코드의 IR 노드 하나가 되는 바이트코드의 어림값.
 *
 * 계산 위주의 코드는 1~2바이트임. 호출·객체 생성·인라인 함수가 많은 코드는 3~6바이트라 실제보다 작게 어림함. 그래도 상한이
 * [MAX_POINTS_PER_METHOD]보다 커지지는 않음.
 */
private const val BYTES_PER_NODE = 2

/**
 * IR 트리를 돌며 변이 대상 호출을 `if (isMutantActive(id)) 바꾼 식 else 원래 식`으로 바꿔 넣음.
 *
 * 이렇게 모든 변이체를 한 빌드에 넣어 두는 방식을 mutant schemata라고 함. 변이체마다 다시 컴파일할 필요가
 * 없고, 테스트 JVM을 띄울 때 켤 변이체 번호만 넘김.
 *
 * 번호는 `<모듈 경로>#<순번>` 꼴이고 순번은 모듈 안에서 방문 순서대로 매김. 같은 소스를 다시 컴파일하면 같은 번호가
 * 나옴. 테스트 JVM 하나에 여러 모듈의 변이체가 함께 올라가므로, Gradle 플러그인이 모듈마다 고유한 경로를 [module]로 줌.
 *
 * 변이 지점이 [MAX_POINTS_PER_METHOD]보다 많거나 원래 코드와 합쳐 64KB를 넘을 함수·람다·초기값은 소스 순서로 앞에서부터 상한
 * 안의 지점만 변이하고, 나머지는 [messages]로 경고한 뒤 [scope]에 남김.
 */
class MutationTransformer(
    private val context: IrPluginContext,
    private val operators: List<MutationOperator>,
    private val module: String = "",
    private val excludedRoots: List<File> = emptyList(),
    private val messages: MessageCollector,
    private val scope: ScopeRecord = ScopeRecord(),
) : IrElementTransformerVoid() {
    private var nextIndex = 0
    // 호출을 바꾸는 변이는 [call]로 같은 자리의 다른 호출과 가름. `&&`·`||`는 호출이 아니라 null임.
    private data class SourceMutation(
        val file: String, val start: Int, val end: Int, val operator: String, val call: IrSimpleFunctionSymbol?,
    )
    // power-assert 등이 같은 소스 비교를 여러 갈래에 복사해도 하나의 변이체로 함께 바꿈.
    private val sourceMutants = mutableMapOf<SourceMutation, Int>()
    private lateinit var file: IrFile
    private lateinit var constants: BackendConstants
    private val constantPlans = mutableMapOf<IrExpression, FoldedExpression?>()

    /**
     * 바꿔도 늘 같은 값을 내는 산술 호출([ReplaceArithmetic.alwaysSame]). 안쪽 호출을 바꾸기 전 원래 IR에서 오른쪽을
     * K2 상수 계산으로 구해 둠. `x / (3 - 2)`의 `3 - 2`는 바뀐 뒤에는 변이 갈래를 가진 식이라 `1`로 보이지 않음.
     */
    private val sameArithmetic = HashSet<IrCall>()
    private lateinit var originalCode: OriginalCodeFacts
    private lateinit var smartCasts: SmartCasts
    // `smart_cast_skipped`로 이미 남긴 비교. power-assert 등의 복사본도 한 줄만 남김.
    private val smartCastRecords = mutableSetOf<SourceMutation>()
    private val unreachable get() = originalCode.unreachable
    private lateinit var isMutantActive: IrSimpleFunctionSymbol
    private val suspendReturns = mutableMapOf<IrReturn, SuspendReturn>()
    private lateinit var suspendHolder: SuspendReturnHolder
    private var selectSuspendResult: IrSimpleFunctionSymbol? = null
    private var selectSuspendResultKeepingMarker: IrSimpleFunctionSymbol? = null
    /** 지금까지 넣은 변이체. 변환이 끝나면 목록 파일로 씀. */
    val mutants = mutableListOf<Mutant>()

    // 지금 방문 중인 함수·프로퍼티 초기값·`init` 블록. 람다 안이면 람다가 맨 위임. 새로 만든 식과 임시 변수의 소속으로 씀.
    private val owners = ArrayDeque<IrSymbol>()

    // 컴파일러가 만든 비교. `?.`·`?:`를 풀며 넣은 널 검사와, 백엔드가 switch 등으로 바꿔 쓰는 `when (x)`의 `x == 값`과
    // 그 판단에 걸린 조건임. 소스 위치는 있지만 사용자가 쓴 비교가 아니라 변이하지 않음.
    private val generatedComparisons = mutableSetOf<IrExpression>()

    // 변이 지점이 너무 많아 통째로 건너뛰는 프로퍼티 초기값과 `init` 블록.
    private val oversizedInitializers = mutableSetOf<IrDeclaration>()
    private val budgetedEntryConstructors = mutableSetOf<IrFunction>()

    // 크기 상한 때문에 변이하지 않기로 한 지점. 상한 안에서 앞쪽만 고르므로 뒤쪽 호출·`&&`·`||`·`return`이 들어감.
    private val skippedSites = mutableSetOf<IrElement>()

    /** `@Suppress("mutakt")`를 붙인 식·문장 안의 IR 식. [skippedSites]에도 넣어 변이하지 않고, 메서드 상한에도 세지 않음. */
    private val suppressedCode = mutableSetOf<IrElement>()

    // 이미 표시한 `when` 블록. 크기를 셀 때와 변환할 때 두 번 만나도 한 번만 표시함.
    private val markedBlocks = mutableSetOf<IrBlock>()
    private val literalWhens = mutableMapOf<IrBlock, LiteralWhen>()
    private val markedChoices = mutableSetOf<IrWhen>()
    private val subjectlessSwitches = mutableMapOf<IrWhen, LiteralWhen>()
    private val literalCases = mutableSetOf<IrCall>()
    private lateinit var writtenLogic: SourceLogicalOperators
    private val branchEqualities = mutableSetOf<IrCall>()
    private val enumGuardJoins = mutableMapOf<IrBlock, List<IrWhen>>()
    private val savedGuardLeft = mutableMapOf<IrWhen, IrVariable>()
    private val mixedEnumWhens = mutableSetOf<IrBlock>()
    // This original branch forces Kotlin to test enum keys in order, without an eager ordinal read.
    private val sequentialEnumChecks = mutableMapOf<IrBlock, IrBranch>()

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    override fun visitFile(declaration: IrFile): IrFile {
        // 생성기가 빌드 디렉터리에 쓴 소스처럼 사용자가 고칠 수 없는 파일은 건너뜀. 경로는 디렉터리 단위로 비교해서
        // `build`를 빼도 `build-logic`은 남음. Windows에서는 대소문자를 가리지 않음.
        if (excludedRoots.any { File(declaration.fileEntry.name).startsWith(it) }) {
            scope.add("source", declaration.fileEntry.name, detail = "excluded")
            return declaration
        }
        if (declaration.isSuppressed()) {
            scope.add("source", declaration.fileEntry.name, detail = "suppressed")
            scope.add("suppressed", declaration.fileEntry.name, name = "file")
            return declaration
        }
        scope.add("source", declaration.fileEntry.name, detail = "included")
        file = declaration
        writtenLogic = SourceLogicalOperators(declaration)
        constants = BackendConstants(declaration, context.irBuiltIns)
        constantPlans.clear()
        suspendReturns.clear()
        originalCode = analyzeOriginalCode(declaration, context.irBuiltIns, ::constantValue)
        sameArithmetic.clear()
        if (ReplaceArithmetic in operators) declaration.acceptVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

            override fun visitCall(expression: IrCall) {
                if (ReplaceArithmetic.targets(expression, context.irBuiltIns) &&
                    ReplaceArithmetic.alwaysSame(expression, expression.arguments[1]?.let(::constantValue))
                ) sameArithmetic += expression
                super.visitCall(expression)
            }
        })
        val finder = context.finderForSource(declaration)
        smartCasts = SmartCasts(declaration, context.irBuiltIns, finder::findClass, originalCode)
        // 함수 심볼은 파일마다 그 파일이 보는 의존성에서 찾아야 함(K2 컴파일러 API의 요구). `findFunctions`는 Java static
        // 메서드를 찾지 못해서, 클래스를 찾아 그 안의 함수에서 고름.
        val methods = finder.findClass(MUTANT_SWITCH)
            ?.takeIf { it.owner.visibility == DescriptorVisibilities.PUBLIC }
            ?.functions.orEmpty()
        fun runtimeMethod(name: String, matches: (IrSimpleFunction) -> Boolean) = methods.singleOrNull {
            val fn = it.owner
            fn.name.asString() == name && fn.visibility == DescriptorVisibilities.PUBLIC &&
                fn.parameters.all { p -> p.kind == IrParameterKind.Regular } && matches(fn)
        }
        val gate = runtimeMethod(GENERATED_GATE_NAME) { fn ->
            fn.typeParameters.isEmpty() && fn.returnType == context.irBuiltIns.booleanType &&
                fn.parameters.size == 2 && fn.parameters[0].type.makeNotNull().isString() &&
                fn.parameters[1].type == context.irBuiltIns.intType
        }
        if (gate == null) {
            missingRuntimeMethod(GENERATED_GATE_NAME)
            return declaration
        }
        isMutantActive = gate
        selectSuspendResult = runtimeMethod(SELECT_RESULT) { it.isResultSelector(keepMarker = false) }
        selectSuspendResultKeepingMarker = runtimeMethod(SELECT_KEEPING_MARKER) { it.isResultSelector(keepMarker = true) }
        suppressExpressions(declaration)
        skipOversizedInitializers(declaration, declaration.name)
        suspendHolder = SuspendReturnHolder(context, declaration)
        return super.visitFile(declaration).also { suspendHolder.attach() }
    }

    // The generated call supplies a single type argument T. Both value parameters and the
    // result must use that unbounded T, otherwise erasure or an inserted cast can change the call.
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrSimpleFunction.isResultSelector(keepMarker: Boolean): Boolean {
        val t = typeParameters.singleOrNull() ?: return false
        if (parameters.size != (if (keepMarker) 4 else 3)) return false
        return t.superTypes.all { it.classifierOrNull == context.irBuiltIns.anyClass } &&
            returnType.classifierOrNull == t.symbol && parameters[0].type.classifierOrNull == t.symbol &&
            parameters[1].type == context.irBuiltIns.booleanType && parameters[2].type.classifierOrNull == t.symbol &&
            (!keepMarker || parameters[3].type.classifierOrNull == context.irBuiltIns.anyClass)
    }

    private fun missingRuntimeMethod(name: String) {
        messages.report(CompilerMessageSeverity.ERROR,
            "mutakt: missing or incompatible MutantSwitch.$name. Put mutakt-runtime matching the compiler plugin version on the compile classpath.")
    }

    override fun visitClass(declaration: IrClass): IrStatement {
        if (declaration.isSuppressed()) {
            recordSuppressed(declaration, "class ${declaration.name}")
            return declaration
        }
        skipOversizedInitializers(declaration, declaration.name.asString())
        return super.visitClass(declaration)
    }

    // Kotlin 2.5 can mark a reference's generated invoke adapter as LOCAL_FUNCTION_FOR_LAMBDA.
    // Only the bound expressions, e.g. make(!flag) in make(!flag)::send, come from the caller.
    override fun visitRichCallableReference(expression: IrRichCallableReference<*>): IrExpression {
        val bound = expression.boundValues
        for (i in bound.indices) bound[i] = bound[i].transform(this, null)
        return expression
    }

    override fun visitFunction(declaration: IrFunction): IrStatement {
        if (declaration.origin !in MUTABLE_ORIGINS) return declaration
        if (declaration.isSuppressed()) {
            recordSuppressed(declaration, "function ${declaration.name}")
            return declaration
        }
        // 함수마다 자기 JVM 메서드에 들어갈 코드만 셈. 인라인 함수에 넘긴 람다는 바깥 함수와 함께 세어 이미 상한 안임.
        val lambda = declaration.origin == IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
        val what = if (lambda) "lambda" else "function ${declaration.name}"
        if (declaration in oversizedInitializers ||
            (!budgetedEntryConstructors.remove(declaration) && limitMutations(listOf(declaration), what))) {
            visitSeparateCode(declaration)
            return declaration
        }
        return inside(declaration.symbol) { super.visitFunction(declaration) }
    }

    /** 프로퍼티에 붙인 억제는 초기값·위임·getter·setter를 모두 뺌. 애너테이션은 이 선언에만 붙고 접근자에는 옮겨지지 않음. */
    override fun visitProperty(declaration: IrProperty): IrStatement {
        if (declaration.isSuppressed()) {
            recordSuppressed(declaration, "property ${declaration.name}")
            return declaration
        }
        return super.visitProperty(declaration)
    }

    override fun visitLocalDelegatedProperty(declaration: IrLocalDelegatedProperty): IrStatement {
        if (declaration.isSuppressed()) {
            recordSuppressed(declaration, "property ${declaration.name}")
            return declaration
        }
        return super.visitLocalDelegatedProperty(declaration)
    }

    /** 지역 변수는 초기값만 뺌. 뒤에서 대입하는 식은 따로 쓴 코드라 그대로 변이함. */
    override fun visitVariable(declaration: IrVariable): IrStatement {
        if (declaration.isSuppressed()) {
            recordSuppressed(declaration, "variable ${declaration.name}")
            return declaration
        }
        return super.visitVariable(declaration)
    }

    /** 매개변수는 기본값만 뺌. */
    override fun visitValueParameter(declaration: IrValueParameter): IrStatement {
        if (declaration.isSuppressed()) {
            recordSuppressed(declaration, "parameter ${declaration.name}")
            return declaration
        }
        return super.visitValueParameter(declaration)
    }

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    override fun visitField(declaration: IrField): IrStatement {
        // `const val`의 값은 컴파일할 때 정해져야 해서 실행 중에 고르는 식으로 바꿀 수 없음.
        if (declaration.correspondingPropertySymbol?.owner?.isConst == true) return declaration
        if (declaration in oversizedInitializers) {
            visitSeparateCode(declaration)
            return declaration
        }
        return inside(declaration.symbol) { super.visitField(declaration) }
    }

    override fun visitAnonymousInitializer(declaration: IrAnonymousInitializer): IrStatement {
        if (declaration in oversizedInitializers) {
            visitSeparateCode(declaration)
            return declaration
        }
        return inside(declaration.symbol) { super.visitAnonymousInitializer(declaration) }
    }

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    override fun visitEnumEntry(declaration: IrEnumEntry): IrStatement {
        if (declaration.isSuppressed()) {
            recordSuppressed(declaration, "enum entry ${declaration.name}")
            return declaration
        }
        if (declaration !in oversizedInitializers) {
            // EnumClassLowering moves this expression and its temporaries into the entry field.
            inside(declaration.symbol) { declaration.initializerExpression?.transformChildrenVoid() }
        } else {
            declaration.initializerExpression?.let(::visitSeparateCode)
        }
        // An entry-specific super call already lives in this subclass constructor.
        declaration.correspondingClass?.accept(this, null)
        return declaration
    }

    /**
     * 크기 때문에 통째로 건너뛴 [declaration] 안에서도 따로 JVM 메서드가 되는 람다·지역 함수와 따로 클래스가 되는 지역·익명
     * 클래스는 자기 상한으로 변이함. 인라인 함수에 넘긴 람다는 바깥 메서드에 펼쳐져 함께 건너뜀.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun visitSeparateCode(declaration: IrElement) {
        val inlined = mutableSetOf<IrFunction>()
        val separate = mutableListOf<IrElement>()
        declaration.acceptChildrenVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

            override fun visitClass(declaration: IrClass) {
                separate += declaration
            }

            override fun visitRichCallableReference(expression: IrRichCallableReference<*>) {
                for (value in expression.boundValues) value.acceptVoid(this)
            }

            override fun visitFunction(declaration: IrFunction) {
                if (declaration in inlined) super.visitFunction(declaration) else separate += declaration
            }

            override fun visitFunctionAccess(expression: IrFunctionAccessExpression) {
                for ((parameter, argument) in expression.symbol.owner.parameters.zip(expression.arguments)) {
                    if (argument is IrFunctionExpression && parameter.isInlineParameter()) inlined += argument.function
                }
                super.visitFunctionAccess(expression)
            }
        })
        separate.forEach { it.accept(this, null) }
    }

    private inline fun <T> inside(owner: IrSymbol, visit: () -> T): T {
        owners.addLast(owner)
        try {
            return visit()
        } finally {
            owners.removeLast()
        }
    }

    /**
     * `@Suppress("mutakt")`가 붙었는지. 붙은 함수·클래스·파일·프로퍼티·지역 변수·매개변수는 안쪽까지 통째로 변이하지 않고
     * 경고도 하지 않음. 식·문장은 [suppressExpressions]에서 FIR가 해석한 애너테이션의 범위를 확인함.
     *
     * 표준 라이브러리의 애너테이션이라 의존성 없이 씀. 컴파일러는 모르는 이름이어도 경고하지 않아 `-Werror`에도 안전함.
     */
    private fun IrAnnotationContainer.isSuppressed(): Boolean {
        val names = getAnnotation(SUPPRESS)?.arguments?.firstOrNull() as? IrVararg ?: return false
        return names.elements.any { (it as? IrConst)?.value == "mutakt" }
    }

    /**
     * [container]의 프로퍼티 초기값과 `init` 블록을 함께 세어 상한을 넘으면 모두 건너뛰게 함.
     *
     * 클래스의 것은 생성자에, 파일과 `object`의 것은 static 초기화 메서드에 모두 함께 들어가서 하나씩 세면 안 됨.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun skipOversizedInitializers(container: IrDeclarationContainer, name: String) {
        fun initializers(of: IrDeclarationContainer) = of.declarations.mapNotNull {
            when (it) {
                is IrProperty -> it.backingField
                is IrField, is IrAnonymousInitializer -> it
                else -> null
            }
        }
        fun limit(declarations: List<IrDeclaration>, description: String) {
            if (limitMutations(declarations, description)) oversizedInitializers += declarations
        }
        if (container is IrClass && container.isEnumClass) {
            val (static, instance) = initializers(container).partition {
                (it is IrField && it.isStatic) || (it is IrAnonymousInitializer && it.isStatic)
            }
            val entries = container.declarations.filterIsInstance<IrEnumEntry>().filterNot { it.isSuppressed() }
            val companion = container.declarations.filterIsInstance<IrClass>().firstOrNull { it.isCompanion && !it.isSuppressed() }
            limit(entries + static + companion?.let(::initializers).orEmpty(), "static initializers of $name")
            limit(instance, "initializers of $name")
        } else if (container is IrClass && container.kind == ClassKind.ENUM_ENTRY) {
            val constructors = container.declarations.filterIsInstance<IrConstructor>()
            budgetedEntryConstructors += constructors
            limit(constructors + initializers(container), "initializers of $name")
        } else if (container !is IrClass || !container.isCompanion || (container.parent as? IrClass)?.isEnumClass != true) {
            limit(initializers(container), "initializers of $name")
        }
    }

    /**
     * [file]에서 `@Suppress("mutakt")`를 붙인 식·문장마다 [scope]에 남기고, 그 소스 범위 안의 IR 식을 [suppressedCode]에 넣음.
     * 범위 안의 람다·지역 클래스도 함께 빠짐. 크기 상한을 세기 전에 해야 이 지점들이 상한을 차지하지 않음.
     */
    private fun suppressExpressions(file: IrFile) {
        val ranges = suppressedExpressionRanges(file)
        if (ranges.isEmpty()) return
        ranges.sortedBy { it.first }.forEach { recordSuppressed(it.first, it.last + 1, "expression") }
        file.acceptChildrenVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                // 식 본문의 암시적 `return`처럼 길이가 없는 생성 코드는 범위 끝에 놓여도 그 식의 일부가 아님.
                if (element is IrExpression && element.startOffset >= 0 && element.startOffset < element.endOffset &&
                    ranges.any { element.startOffset >= it.first && element.endOffset <= it.last + 1 }
                ) {
                    suppressedCode += element
                    skippedSites += element
                }
                element.acceptChildrenVoid(this)
            }
        })
    }

    /** `@Suppress("mutakt")`가 붙어 변이하지 않는 [declaration]을 [scope]에 남김. */
    private fun recordSuppressed(declaration: IrDeclaration, name: String) {
        recordSuppressed(declaration.startOffset, declaration.endOffset, name)
    }

    private fun recordSuppressed(start: Int, end: Int, name: String) {
        scope.add("suppressed", file.fileEntry.name, lineOf(start), name)
        if (start < 0 || end <= start) return
        val column = file.fileEntry.getColumnNumber(start) + 1
        val endColumn = file.fileEntry.getColumnNumber(end - 1) + 1
        scope.add("skipped_range", file.fileEntry.name, lineOf(start), name,
            "reason=suppressed;column=$column;end_line=${lineOf(end - 1)};end_column=$endColumn")
    }

    /** [file]의 1부터 세는 줄 번호. */
    private fun lineOf(offset: Int) = file.fileEntry.getLineNumber(offset) + 1

    /**
     * [code]의 변이 지점이 상한을 넘으면 소스 순서로 앞에서부터 상한 안의 지점만 남기고 나머지를 [skippedSites]에 넣음.
     * 첫 선언의 위치에 경고하고 [scope]에 `size_limit`을 남김. 하나도 남기지 못하면 `true`를 돌려줘 [code]를 통째로 건너뜀.
     *
     * 같은 소스 자리의 복사본(inline 람다의 여러 복사본, power-assert)은 함께 남기거나 함께 버림. 상한을 넘는 첫 자리에서
     * 멈추고 그 뒤는 더 작은 것이 있어도 고르지 않아, 변이하지 않은 범위가 "몇 번째 줄부터"로 하나임.
     */
    private fun limitMutations(code: List<IrElement>, what: String): Boolean {
        val sizes = code.map(::sizeOf)
        val sites = sizes.flatMap { it.sites }
        val points = sites.sumOf { it.weight }
        val originalBytes = sizes.sumOf { it.nodes } * BYTES_PER_NODE
        val limit = minOf(MAX_POINTS_PER_METHOD.toLong(), (MAX_METHOD_BYTES - originalBytes) / BYTES_PER_POINT).coerceAtLeast(0)
        if (points <= limit) return false
        val groups = LinkedHashMap<SiteKey, MutableList<Site>>()
        sites.forEach { groups.getOrPut(it.key) { mutableListOf() } += it }
        val ordered = groups.values.toList()
        var used = 0L
        var firstSkipped = ordered.size
        for ((index, group) in ordered.withIndex()) {
            val weight = group.sumOf { it.weight }
            if (used + weight > limit) {
                firstSkipped = index
                break
            }
            used += weight
        }
        val skipped = ordered.drop(firstSkipped)
        val whole = used == 0L
        if (!whole) skipped.forEach { group -> group.forEach { skippedSites += it.element } }
        val start = code.first().startOffset
        val firstLine = lineOf(skipped.first().first().position)
        messages.report(
            // -Werror(allWarningsAsErrors)도 오류로 바꾸지 않는 경고임. WARNING이면 이 경고 하나로 그런 빌드의 컴파일이 실패함.
            CompilerMessageSeverity.FIXED_WARNING,
            if (whole) {
                "mutakt: $what not mutated: $points mutation points, " +
                    "more than the $limit that fit safely in its JVM method"
            } else {
                "mutakt: $what partly mutated: $used of $points mutation points fit safely in its JVM method; " +
                    "points from line $firstLine on are not mutated"
            },
            CompilerMessageLocation.create(
                file.fileEntry.name,
                lineOf(start),
                file.fileEntry.getColumnNumber(start) + 1,
                null,
            ),
        )
        scope.add(
            "size_limit", file.fileEntry.name, lineOf(start), what,
            "mutated=$used;points=$points;first_skipped_line=$firstLine",
        )
        scope.skippedLines(file.fileEntry.name, what, "size_limit",
            skipped.asSequence().flatten().map { lineOf(it.position) })
        return whole
    }

    /** 같은 소스 자리의 변이 지점을 하나로 묶는 열쇠. 종류는 호출 `'c'`, `&&`·`||` `'l'`, 반환 `'r'`임. */
    private data class SiteKey(val start: Int, val end: Int, val kind: Char, val call: IrSimpleFunctionSymbol?)

    /** 변이 지점 하나. [weight]는 이 메서드에 복사된 횟수에 연산자 수를 곱한 값이고 [position]은 줄을 가리킬 자리임. */
    private class Site(val element: IrElement, val key: SiteKey, val weight: Long, val position: Int)

    /** JVM 메서드 하나에 들어갈 코드의 크기. [sites]는 변이 지점, [nodes]는 IR 노드의 수임. */
    private class CodeSize(val sites: List<Site>, val nodes: Long)

    /**
     * [element]와 같은 JVM 메서드에 들어갈 코드의 크기. 변이 지점은 [isMutationPoint]인 호출임.
     *
     * 인라인 함수에 넘긴 람다는 부른 쪽 메서드 안에 펼쳐지는 횟수만큼 함께 셈. 다른 람다와 지역 함수는 따로 메서드가, 지역·익명
     * 클래스는 따로 클래스가 되어 뺌. 이들은 [visitFunction]과 [visitClass]에서 따로 셈.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun sizeOf(element: IrElement): CodeSize {
        val sites = mutableListOf<Site>()
        var nodes = 0L
        var copies = 1L
        // 억제한 선언 안의 지점은 변이하지 않아 세지 않음. 원래 코드는 그대로 같은 메서드에 들어가 노드는 셈.
        val suppressedProperty = (element as? IrField)?.correspondingPropertySymbol?.owner?.isSuppressed() == true
        var suppressed = if (suppressedProperty || (element as? IrDeclaration)?.isSuppressed() == true) 1 else 0
        val inlinedLambdas = mutableMapOf<IrFunction, Int>()
        fun countSite(source: IrExpression, kind: Char, weight: Long = copies, position: Int = source.startOffset) {
            if (suppressed > 0 || source in suppressedCode || source in unreachable) return
            val key = SiteKey(source.startOffset, source.endOffset, kind, (source as? IrCall)?.symbol)
            sites += Site(source, key, weight, position)
        }
        element.acceptChildrenVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                nodes += copies
                // 백엔드가 값 하나로 접을 산술 식은 노드 하나로 셈. 안에 변이할 비교가 있으면 접히지 않음.
                if (element is IrExpression && element.isConstant(allowMutationPoints = false)) return
                element.acceptChildrenVoid(this)
            }

            override fun visitFunction(declaration: IrFunction) {
                val count = inlinedLambdas[declaration] ?: return
                val previous = copies
                copies = (copies * count).coerceAtMost(MAX_METHOD_BYTES.toLong())
                super.visitFunction(declaration)
                copies = previous
            }

            override fun visitClass(declaration: IrClass) = Unit

            override fun visitDeclaration(declaration: IrDeclarationBase) {
                val hidden = declaration.isSuppressed()
                if (hidden) suppressed++
                super.visitDeclaration(declaration)
                if (hidden) suppressed--
            }

            override fun visitFunctionAccess(expression: IrFunctionAccessExpression) {
                // `forEach { }`나 `IntArray(n) { }`의 람다처럼 인라인 매개변수에 바로 넘긴 람다만 펼쳐짐.
                for ((parameter, argument) in expression.symbol.owner.parameters.zip(expression.arguments)) {
                    if (argument is IrFunctionExpression && parameter.isInlineParameter()) {
                        inlinedLambdas[argument.function] = inlineCopies(parameter)
                    }
                }
                super.visitFunctionAccess(expression)
            }

            override fun visitBlock(expression: IrBlock) {
                // 변환보다 먼저 세므로 `when (x)`의 비교 같은 것을 여기서 표시해야 빠짐.
                markGeneratedComparisons(expression)
                super.visitBlock(expression)
            }

            override fun visitCall(expression: IrCall) {
                if (expression in literalCases && expression.startOffset != UNDEFINED_OFFSET && smartCastOperator(expression) == null) {
                    countSite(expression, 'c')
                }
                if (countFolded(expression)) return
                if (isMutationPoint(expression)) {
                    countSite(expression, 'c')
                }
                super.visitCall(expression)
            }

            override fun visitStringConcatenation(expression: IrStringConcatenation) {
                if (!countFolded(expression)) super.visitStringConcatenation(expression)
            }

            override fun visitGetField(expression: IrGetField) {
                if (!countFolded(expression)) super.visitGetField(expression)
            }

            private fun countFolded(expression: IrExpression): Boolean {
                val plan = constantPlan(expression) ?: return false
                nodes += copies
                if (!plan.exceedsCopyBudget) for (site in plan.includedPoints) {
                    countSite(site.source, if (site.operator == null) 'l' else 'c')
                }
                return true
            }

            override fun visitWhen(expression: IrWhen) {
                markSubjectlessSwitch(expression)
                if (logicalOperands(expression) != null) {
                    countSite(expression, 'l')
                }
                super.visitWhen(expression)
            }

            override fun visitReturn(expression: IrReturn) {
                val count = returnMutations(expression).size
                if (count > 0) {
                    countSite(expression, 'r', copies * count, returnPosition(expression))
                }
                super.visitReturn(expression)
            }
        })
        return CodeSize(sites, nodes)
    }

    /** 소스가 있는 inline 함수가 매개변수를 읽는 횟수. 다른 inline 함수로 전달하는 경우도 셈. */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun inlineCopies(parameter: IrValueParameter, visiting: Set<IrValueParameter> = emptySet()): Int {
        if (parameter in visiting) return MAX_METHOD_BYTES
        val body = (parameter.parent as? IrFunction)?.body ?: return 1
        var copies = 0
        val forwarded = mutableSetOf<IrExpression>()
        body.acceptChildrenVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

            override fun visitFunctionAccess(expression: IrFunctionAccessExpression) {
                for ((target, argument) in expression.symbol.owner.parameters.zip(expression.arguments)) {
                    if (argument is IrGetValue && argument.symbol == parameter.symbol && target.isInlineParameter()) {
                        copies = (copies + inlineCopies(target, visiting + parameter)).coerceAtMost(MAX_METHOD_BYTES)
                        forwarded += argument
                    }
                }
                super.visitFunctionAccess(expression)
            }

            override fun visitGetValue(expression: IrGetValue) {
                if (expression.symbol == parameter.symbol && expression !in forwarded) {
                    copies = (copies + 1).coerceAtMost(MAX_METHOD_BYTES)
                }
            }
        })
        return copies.coerceAtLeast(1)
    }

    override fun visitBlock(expression: IrBlock): IrExpression {
        markGeneratedComparisons(expression)
        val literal = literalWhens[expression]
        if (literal == null) {
            val joins = enumGuardJoins.remove(expression).orEmpty().filter {
                it !in unreachable && logicalOperands(it) != null
            }
            val owner = owners.lastOrNull()
            if (joins.isEmpty() || owner == null) return transformOrdinaryBlock(expression)
            return DeclarationIrBuilder(context, owner, expression.startOffset, expression.endOffset).irBlock(resultType = expression.type) {
                val left = irTemporary(irFalse(), nameHint = "guardLeft", isMutable = true)
                joins.forEach { savedGuardLeft[it] = left }
                +transformOrdinaryBlock(expression)
                joins.forEach { savedGuardLeft.remove(it) }
            }
        }
        val owner = owners.lastOrNull() ?: return super.visitBlock(expression)
        val choice = expression.statements.last() as IrWhen
        // `when (@Suppress("mutakt") val x = …)`의 초기값. 분기 비교는 따로 쓴 코드라 그대로 변이함.
        val subject = expression.statements.first() as IrVariable
        if (subject.isSuppressed()) recordSuppressed(subject, "variable ${subject.name}") else subject.transformChildrenVoid()
        expression.statements[expression.statements.lastIndex] = transformLiteralWhen(choice, literal, owner)
        return expression
    }

    private fun transformLiteralWhen(choice: IrWhen, literal: LiteralWhen, owner: IrSymbol): IrExpression {
        val ids = mutableListOf<Int?>()
        val joins = mutableMapOf<IrWhen, Int>()
        for ((index, branch) in choice.branches.withIndex()) {
            for (case in literal.casesByBranch.getOrNull(index).orEmpty()) {
                val id = if (case in skippedSites || case.startOffset == UNDEFINED_OFFSET) null
                    else if (smartCastOperator(case) != null) null.also { recordSmartCast(case, NegateEquality.toString()) }
                    else mutantIndex(case, NegateEquality.toString(), case.symbol).takeUnless { case in unreachable }
                ids += id
            }
            for (join in literal.joinsByBranch.getOrNull(index).orEmpty()) {
                if (logicalOperands(join) != null) {
                    val id = mutantIndex(join, ReplaceLogical.toString(), call = null)
                    if (join !in unreachable) joins[join] = id
                }
            }
            branch.result = branch.result.transform(this, null)
        }
        if (ids.all { it == null } && joins.isEmpty()) return choice
        val builder = DeclarationIrBuilder(context, owner, choice.startOffset, choice.endOffset)
        return literal.emit(builder, ids, joins) { builder.isActive(it) }
    }

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun transformOrdinaryBlock(expression: IrBlock): IrExpression {
        val owner = owners.lastOrNull()
        if (mixedEnumWhens.remove(expression) && owner != null) {
            val builder = DeclarationIrBuilder(context, owner, expression.startOffset, expression.endOffset)
            val subject = expression.statements.first() as IrVariable
            val choice = expression.statements.last() as IrWhen
            val mixed = MixedEnumWhen(builder, subject, choice)
            branchEqualities += mixed.resultComparisons
            super.visitBlock(expression)
            return mixed.emit(expression, isMutantActive)
        }
        val branch = sequentialEnumChecks.remove(expression)
        val original = branch?.condition
        val result = super.visitBlock(expression)
        // A gate can hide the call that prevented EnumWhenLowering, even when other keys had
        // no room for gates. Keep the original sequential dispatch in that case.
        if (branch != null && branch.condition !== original) expression.origin = null
        return result
    }

    /** [expression]이 `?.`·`?:`·`when (x)`를 풀어 쓴 블록이면 변이하지 않을 비교를 [generatedComparisons]에 넣음. */
    private fun markGeneratedComparisons(expression: IrBlock) {
        if (!markedBlocks.add(expression)) return
        if (expression.origin == IrStatementOrigin.SAFE_CALL || expression.origin == IrStatementOrigin.ELVIS) {
            // 모양은 `{ val tmp = 왼쪽; when { tmp == null -> ...; else -> ... } }`임.
            (expression.statements.last() as? IrWhen)?.branches?.first()?.let { generatedComparisons += it.condition }
        }
        val subject = expression.statements.firstOrNull() as? IrVariable
        val choice = expression.statements.lastOrNull() as? IrWhen
        if (expression.origin == IrStatementOrigin.WHEN && subject != null && choice != null) {
            markedChoices += choice
            val branches = choice.branches
            // 모양은 `{ val subject = x; when { subject == 1 -> ...; else -> ... } }`임. 분기가 없으면 `when`이 빠짐.
            val rewritten = rewrittenComparisons(expression, branches, subject)
            generatedComparisons += rewritten
            if (expression.statements.size == 2 && NegateEquality in operators) {
                LiteralWhen.from(subject, choice, rewritten.toSet(), ::constantValue, writtenLogic)?.let { literal ->
                    literalWhens[expression] = literal
                    literalCases += literal.cases
                }
            }
            val enumKeys = if (subject.type.getClass()?.isEnumClass == true) branches.beforeDefault().flatMap {
                caseComparisons(it.condition.withoutGuard(), subject).orEmpty()
            } else emptyList()
            val runtimeKey = expression.statements.size == 2 && NegateEquality in operators && enumKeys.any {
                val key = it.arguments[1]!!
                key !is IrGetEnumValue && !key.isNullConst()
            }
            val eqeq = context.irBuiltIns.eqeqSymbol
            val sequential = runtimeKey && MixedEnumWhen.hasSequentialKey(choice, subject, eqeq) { it.isConstant() }
            val skipReason = "declaration in dispatch".takeIf {
                runtimeKey && !sequential && MixedEnumWhen.conditionDeclaresCode(choice, subject, eqeq)
            }
            val joins = mutableListOf<IrWhen>()
            if (skipReason != null) {
                skipMixedDispatch(enumKeys + MixedEnumWhen.resultComparisons(choice, subject, eqeq), skipReason)
                // Kotlin still needs to see subject comparisons inside the native branch conditions and results.
                fun keepShape(value: IrExpression) {
                    if (value !is IrWhen || MixedEnumWhen.comparisonsIn(value, subject, eqeq).isEmpty()) return
                    if (value in writtenLogic) joins += value
                    markSubjectlessSwitch(value)
                    subjectlessSwitches.remove(value)?.let { skipMixedDispatch(it.cases, "rewritten result") }
                    value.branches.forEach { keepShape(it.condition); keepShape(it.result) }
                }
                branches.forEach { keepShape(it.condition); keepShape(it.result) }
            }
            val mixed = runtimeKey && skipReason == null
            val guarded = if (mixed) {
                if (sequential) {
                    // A real call prevents the native ordinal read. Preserve that once the gate hides the call.
                    expression.origin = null
                    sequentialEnumChecks.remove(expression)
                    branchEqualities += MixedEnumWhen.resultComparisons(choice, subject, eqeq)
                } else {
                    mixedEnumWhens += expression
                    sequentialEnumChecks.remove(expression)
                }
                enumKeys
            } else guardedLiteralKeys(subject, branches, rewritten)
            branchEqualities += guarded
            generatedComparisons.removeAll(guarded.toSet())
            val allowWritten = guarded.isNotEmpty() || rewritten.isEmpty() || expression in literalWhens
            for (branch in branches) {
                if (!isElseBranch(branch) && branch.condition.testsSubject(subject)) {
                    markCaseLogic(branch.condition, allowWritten, joins)
                }
            }
            if ((guarded.isNotEmpty() || skipReason != null) && joins.isNotEmpty()) enumGuardJoins[expression] = joins.distinct()
        }
    }

    /**
     * 원래 enum 분기 모양을 유지해야 하는 비교의 위치와 사유를 기록함. 본문 안의 다른 소스 연산은 계속 변이함.
     */
    private fun skipMixedDispatch(comparisons: List<IrCall>, reason: String) {
        for (call in comparisons.distinct()) {
            generatedComparisons += call
            if (call.startOffset == UNDEFINED_OFFSET) continue
            val position = pointPosition(call, NegateEquality.toString())
            val column = file.fileEntry.getColumnNumber(position) + 1
            scope.add(
                "dispatch_skipped", file.fileEntry.name, lineOf(position), NegateEquality.toString(),
                "column=$column;reason=$reason",
            )
        }
    }

    /**
     * The JVM also turns a subjectless when comparing the same local to constants into a switch.
     * `if`·`else if`도 같은 `when`이라 함께 봄. 빠뜨리면 변이체가 꺼진 빌드에서도 switch가 if 사슬이 됨.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun markSubjectlessSwitch(choice: IrWhen) {
        if (choice.origin != IrStatementOrigin.WHEN && choice.origin != IrStatementOrigin.IF) return
        if (!markedChoices.add(choice) || NegateEquality !in operators) return
        var first = choice.branches.firstOrNull()?.condition
        while (first is IrWhen && first.origin == IrStatementOrigin.OROR) first = first.branches.firstOrNull()?.condition
        val read = (first as? IrCall)?.arguments?.firstOrNull() as? IrGetValue ?: return
        val subject = read.symbol.owner
        val cases = switchComparisons(choice.branches, subject)
        if (cases.isEmpty()) return
        val literal = LiteralWhen.from(subject, choice, cases, ::constantValue, writtenLogic) ?: return
        subjectlessSwitches[choice] = literal
        literalCases += literal.cases
        generatedComparisons += literal.cases
    }

    /**
     * A guard prevents ordinary switch dispatch. EnumWhenLowering still reads ordinal eagerly.
     * Only specialize enum literals (or an explicit null key) when each branch has a known key.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun guardedLiteralKeys(subject: IrVariable, branches: List<IrBranch>, rewritten: List<IrCall>): List<IrCall> {
        if (NegateEquality !in operators || rewritten.isEmpty()) return emptyList()
        val enum = subject.type.getClass() ?: return emptyList()
        if (!enum.isEnumClass) return emptyList()
        if (branches.none { (it.condition as? IrWhen)?.origin == IrStatementOrigin.ANDAND }) return emptyList()
        val keys = branches.beforeDefault().flatMap {
            caseComparisons(it.condition.withoutGuard(), subject) ?: return emptyList()
        }
        val lowered = rewritten.toSet()
        return keys.takeIf { calls ->
            calls.all { key ->
                val operand = key.arguments[1]
                key in lowered && (operand is IrGetEnumValue || operand?.isNullConst() == true)
            }
        }.orEmpty()
    }

    /** 분기 조건의 `,`(`||`)와 guard(`&&`)를 이룬 `when`. guard 오른쪽은 사용자가 쓴 식이라 들어가지 않음. */
    private fun markCaseLogic(expression: IrExpression, allowWritten: Boolean, joins: MutableList<IrWhen>) {
        val operands = (expression as? IrWhen)?.let(ReplaceLogical::operands) ?: return
        if (allowWritten && expression in writtenLogic) joins += expression else generatedComparisons += expression
        markCaseLogic(operands.left, allowWritten, joins)
        if (operands.isOr) markCaseLogic(operands.right, allowWritten, joins)
    }

    /**
     * 분기 조건이 `when (x)`의 대상을 검사하는지. `x == 값`, `in`·`!in`(`contains`), `is`·`!is`와 그것을 `,`로 이은 식,
     * guard를 붙인 식임. guard는 왼쪽만 봄.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrExpression.testsSubject(subject: IrVariable): Boolean = when (this) {
        is IrWhen -> ReplaceLogical.operands(this)?.let {
            it.left.testsSubject(subject) && (!it.isOr || it.right.testsSubject(subject))
        } == true
        is IrTypeOperatorCall -> argument.reads(subject)
        is IrCall -> when {
            origin == IrStatementOrigin.EQEQ -> arguments[0].reads(subject)
            symbol == context.irBuiltIns.booleanNotSymbol -> arguments[0]?.testsSubject(subject) == true
            symbol.owner.name.asString() == "contains" -> arguments.any { it.reads(subject) }
            else -> false
        }
        else -> false
    }

    /**
     * `when (x)`의 `x == 값` 중 JVM 백엔드가 다른 코드로 바꿔 쓰는 것. 백엔드의 규칙(SwitchGenerator)을 따름.
     *
     * Int·Char·UInt·String 대상은 분기가 모두 상수와의 비교면 switch가 될 수 있음([becomesSwitch]). 이 비교를 변이하면
     * 백엔드가 if 사슬을 만들어 변이체를 켜지 않아도 느려지고 메서드가 JIT 컴파일 한도를 넘기도 함. switch는 대상의
     * `hashCode()`·`intValue()`를 바로 불러 런타임에 널이 든 대상이 NPE를 내는데, if 사슬은 `else`로 감. enum 대상은
     * [enumComparisons]임.
     *
     * 그 밖의 `when`(Long 대상, 변수와의 비교, `is`·`in`·guard가 섞인 분기)은 평소 빌드도 if 사슬이라 모두 변이함.
     * Short·Byte 대상은 `x.toInt() == 값`으로 비교해서 switch가 되지 않음.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun rewrittenComparisons(block: IrBlock, branches: List<IrBranch>, subject: IrVariable): List<IrCall> {
        val type = subject.type
        if (type.getClass()?.isEnumClass == true) return enumComparisons(block, branches, subject)
        if (type.isDouble() || type.isFloat()) {
            // Keep the original typed comparison intact. A boxed null can throw on unboxing
            // the subject before a dynamic key runs, and IEEE equality differs from boxed equals.
            for (branch in branches) {
                branchEqualities += caseComparisons(branch.condition.withoutGuard(), subject).orEmpty()
            }
            return emptyList()
        }
        return switchComparisons(branches, subject)
    }

    private fun switchComparisons(branches: List<IrBranch>, subject: IrValueDeclaration): List<IrCall> {
        val type = subject.type
        val switchable = type.isInt() || type.isChar() || type.isUInt() || type.isString() || type.isNullableString()
        if (!switchable) return emptyList()
        val cases = branches.beforeDefault().flatMap { caseComparisons(it.condition, subject) ?: return emptyList() }
        val operands = cases.map { it.arguments[1]!! }
        if (!becomesSwitch(type, operands)) return emptyList()
        // The backend must still see constant cases after mutation; otherwise even the
        // inactive-mutant build can lose switch lowering and change null-subject behavior.
        operands.forEach { operand ->
            operand.acceptVoid(object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)
                override fun visitCall(expression: IrCall) {
                    generatedComparisons += expression
                    super.visitCall(expression)
                }
            })
        }
        return cases
    }

    /**
     * 대상 타입이 [type]이고 분기 값이 [operands]인 `when`을 백엔드가 switch로 만드는지.
     *
     * 값은 모두 상수여야 함. 값이 하나뿐이거나 String의 해시가 둘 이하면 if가 더 작아서 switch를 만들지 않음. 다만 Java가
     * `@NotNull`이라고 한 String은 널에서 NPE가 나게 하려고 하나여도 만듦.
     *
     * `BASE + 1`처럼 아직 접히지 않은 상수는 백엔드처럼 접은 값으로 셈. 그래서 `if (x == K - 1)`은 값이 하나라 비교가 되고
     * 키 안의 산술도 변이함. 접지 못한 값은 switch가 된다고 봄.
     */
    private fun becomesSwitch(type: IrType, operands: List<IrExpression>): Boolean {
        if (!operands.all { it.isConstant() }) return false
        val values = operands.map { operand ->
            when {
                operand is IrConst -> operand.value
                operand.enumEntryName() != null -> operand.enumEntryName()
                else -> (constantValue(operand) ?: return true).value
            }
        }.distinct()
        if (!type.isString() && !type.isNullableString()) return values.size > 1
        val hashes = values.filterNotNull().map { it.hashCode() }.distinct().size
        return hashes > 2 || (hashes > 0 && type.hasAnnotation(JvmAnnotationNames.ENHANCED_NULLABILITY_ANNOTATION))
    }

    /**
     * enum 대상 `when`에서 변이하지 않을 비교. 백엔드가 바꿔 쓰는 `x == 항목`·`x == null`과 바꿀지를 가르는 조건 일부임.
     *
     * 백엔드(EnumWhenLowering)는 분기 앞에서 `x.ordinal()`을 읽고 항목 비교를 그 값과의 비교로 바꿈. switch가 안 되는
     * `when`도 그래서 널이 든 대상은 NPE를 냄. 항목 비교를 변이하면 이 읽기가 빠져 `else`로 감.
     *
     * 백엔드는 분기 조건을 하나씩 통째로만 봄. `==`가 아닌 호출이나 대상과 호출을 비교하는 `==`인 조건이 있으면 바꾸지
     * 않음. 이런 조건을 변이하면 변이 빌드에서만 바꾸게 됨. 그래서 `x == f()`·`else if a < b ->`가 있으면 항목 비교까지
     * 모두 변이함. `E.A if a < b ->`는 `&&`로 이은 조건이라 guard 안은 보지 않고 바꿈.
     *
     * 프로퍼티 읽기는 이 판단 전에 백엔드가 필드 읽기로 바꾸기도 함. `in 1..5`도 비교로 풀림. 그래서 프로퍼티와의 비교와
     * 변이하지 않는 조건(`in`, 프로퍼티 읽기)은 그대로 두고 항목 비교도 뺌. `!ok`는 이제 변이하므로 항목 비교도 유지함.
     * 두 빌드가 같은 판단을 받음. 상수 식(`BASE > 5`)은
     * 먼저 상수로 접혀 막지 않음. 변수와의 비교(`f ->`)처럼 판단에 들지 않아 변이함.
     */
    private fun enumComparisons(block: IrBlock, branches: List<IrBranch>, subject: IrVariable): List<IrCall> {
        val kept = mutableListOf<IrCall>()
        for (branch in branches) {
            val condition = branch.condition as? IrCall ?: continue
            // 백엔드가 이 `when`을 바꾸지 못하게 막는 호출. `==`면 대상의 상대 쪽, 아니면 조건 전체임.
            val stopper =
                if (condition.symbol == context.irBuiltIns.eqeqSymbol) condition.otherThan(subject) else condition
            // Kotlin 2.5 also folds comparisons that lack @IntrinsicConstEvaluation. A folded
            // guard cannot prevent the eager enum ordinal read in the ordinary build.
            if (stopper !is IrCall || stopper.isConstant() || constants.folds(stopper)) continue
            if (isCandidatePoint(condition) && !stopper.isPropertyRead()) {
                sequentialEnumChecks[block] = branch
                return emptyList()
            }
            kept += condition
        }
        return kept + branches.flatMap { branch ->
            caseComparisons(branch.condition.withoutGuard(), subject).orEmpty()
                .filter { it.arguments[1] is IrGetEnumValue || it.arguments[1]!!.isNullConst() }
        }
    }

    /** guard가 붙은 분기 조건 `E.A if ok`는 `when { E.A -> ok; else -> false }`라서 그 왼쪽 조건. 아니면 그대로. */
    private fun IrExpression.withoutGuard() =
        if (this is IrWhen && origin == IrStatementOrigin.ANDAND) branches[0].condition else this

    /** 이 식이 [variable]을 그대로 읽는지. */
    private fun IrExpression?.reads(variable: IrVariable) = (this as? IrGetValue)?.symbol == variable.symbol

    /** 이 `==`의 한쪽이 [subject]를 그대로 읽으면 다른 쪽. 대상이 오른쪽에 있어도 됨. 아니면 null. */
    private fun IrCall.otherThan(subject: IrVariable) = when {
        arguments[0].reads(subject) -> arguments[1]
        arguments[1].reads(subject) -> arguments[0]
        else -> null
    }

    /** 프로퍼티의 getter를 부르는지. */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrCall.isPropertyRead() = symbol.owner.correspondingPropertySymbol != null

    /**
     * 백엔드가 상수로 접는 식인지. 리터럴과 `const val`은 이미 상수임. `BASE + 1`·`"a" + KS`처럼 상수에
     * `@IntrinsicConstEvaluation`이 붙은 연산을 쓴 식과 `E.X.name`은 변이가 끝난 뒤 백엔드가 접음.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrExpression.isConstant(allowMutationPoints: Boolean = true): Boolean = when (this) {
        is IrConst -> true
        is IrStringConcatenation -> arguments.all { it.isConstant(allowMutationPoints) }
        is IrCall -> (allowMutationPoints || !isCandidatePoint(this)) && (enumEntryName() != null ||
            (symbol.owner.hasAnnotation(INTRINSIC_CONST_EVALUATION) &&
                arguments.all { it?.isConstant(allowMutationPoints) == true }))
        else -> false
    }

    /** `E.X.name`은 백엔드가 문자열 상수 `"X"`로 접음. enum의 name은 재정의할 수 없음. */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrExpression.enumEntryName(): String? {
        if (this !is IrCall || symbol.owner.correspondingPropertySymbol?.owner?.name?.asString() != "name") return null
        return (arguments.singleOrNull() as? IrGetEnumValue)?.symbol?.owner?.name?.asString()
    }

    override fun visitSetValue(expression: IrSetValue): IrExpression {
        val original = expression.value
        expression.transformChildrenVoid()
        // Compound-assignment origins promise a direct arithmetic call to the JVM optimizer.
        // Mutation replaces that call with a block, so the assignment must use ordinary lowering.
        if (expression.value !== original) expression.origin = null
        return expression
    }

    /** Plan edits on the original IR, before a mutation gate changes which expressions Kotlin folds. */
    private fun constantPlan(expression: IrExpression): FoldedExpression? {
        if (!constantPlans.containsKey(expression)) {
            constantPlans[expression] = if (constants.folds(expression)) {
                FoldedExpression.collect(expression) { part ->
                    val reachable = part !in unreachable
                    when {
                        part is IrCall && isMutationPoint(part) ->
                            operators.filter { it.targetsHere(part) }.map { operator ->
                                val equivalent = operator == ConditionalBoundary && part in originalCode.equivalentBoundaries
                                FoldedSite(part, operator, reachable && !equivalent)
                            }
                        part is IrWhen && logicalOperands(part) != null -> listOf(FoldedSite(part, null, reachable))
                        else -> emptyList()
                    }
                }
            } else null
        }
        return constantPlans[expression]
    }

    private fun constantValue(expression: IrExpression): IrConst? {
        if (expression is IrConst) return expression
        return constants.value(expression)
    }

    private fun foldedMutation(expression: IrExpression): IrExpression? {
        val owner = owners.lastOrNull() ?: return null
        val plan = constantPlan(expression) ?: return null
        if (plan.sites.isEmpty()) return expression
        if (plan.exceedsCopyBudget) {
            val line = lineOf(expression.startOffset)
            val firstSkippedLine = lineOf(plan.includedPoints.first().source.startOffset)
            scope.add("size_limit", file.fileEntry.name, line, "constant expression",
                "mutated=0;points=${plan.includedPoints.size};first_skipped_line=$firstSkippedLine")
            scope.skippedLines(file.fileEntry.name, "constant expression", "size_limit",
                plan.includedPoints.asSequence().map { lineOf(it.source.startOffset) })
            messages.report(CompilerMessageSeverity.FIXED_WARNING, "mutakt: constant expression at ${file.fileEntry.name}:$line not mutated: too large to specialize")
            return expression
        }
        val builder = DeclarationIrBuilder(context, owner, expression.startOffset, expression.endOffset)
        val choices = linkedMapOf<Int, FoldedSite>()
        for (site in plan.sites) {
            if (site.source in skippedSites) continue
            val id = mutantIndex(site.source, site.name, site.symbol)
            // Reserve the number even when the operand is unreachable or the edit has the same result.
            if (site.emitGate) choices[id] = site
        }
        if (choices.isEmpty()) return expression
        return with(builder) {
            irWhen(expression.type, choices.map { (id, site) -> irBranch(isActive(id), site.variant(expression, this)) } +
                irElseBranch(expression))
        }
    }

    override fun visitStringConcatenation(expression: IrStringConcatenation): IrExpression =
        foldedMutation(expression) ?: super.visitStringConcatenation(expression)

    override fun visitGetField(expression: IrGetField): IrExpression =
        foldedMutation(expression) ?: super.visitGetField(expression)

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    override fun visitCall(expression: IrCall): IrExpression {
        foldedMutation(expression)?.let { return it }
        // 안쪽 호출부터 바꿈. `f(a < b)`라면 `a < b`가 먼저 바뀌고, 그 결과가 `f` 호출의 인자가 됨.
        expression.transformChildrenVoid()
        val owner = owners.lastOrNull() ?: return expression
        if (!isCandidatePoint(expression) || expression in skippedSites) return expression
        smartCastOperator(expression)?.let {
            recordSmartCast(expression, it.toString())
            return expression
        }
        val targeting = operators.filter { it.targetsHere(expression) }
        if (expression in unreachable) {
            targeting.forEach { mutantIndex(expression, it.toString(), expression.symbol) }
            return expression
        }

        val builder = DeclarationIrBuilder(context, owner, expression.startOffset, expression.endOffset)
        if (expression in branchEqualities && NegateEquality in targeting) {
            val id = mutantIndex(expression, NegateEquality.toString(), expression.symbol)
            // Branch on the original comparison so Kotlin controls ordinal reads, unboxing,
            // evaluation order and equality. A single active ID flips only its Boolean outcome.
            return with(builder) {
                irIfThenElse(expression.type, expression, irEquals(isActive(id), irFalse()), isActive(id))
            }
        }
        // 피연산자를 임시 변수로 바꾸면 소스 자리를 잃어서 연산자 자리는 먼저 찾아 둠.
        val positions = targeting.associateWith { pointPosition(expression, it.toString()) }
        return builder.irBlock(resultType = expression.type) {
            // 피연산자를 임시 변수에 한 번만 계산하고 비교만 갈래로 나눔. 갈래마다 피연산자를 복사하면 비교가 중첩될 때
            // 코드가 갈래 수의 거듭제곱으로 불어남.
            val parameters = expression.symbol.owner.parameters
            val reads = expression.arguments.mapIndexed { i, argument ->
                val receiver = parameters[i].kind == IrParameterKind.DispatchReceiver
                when {
                    // `@JvmStatic`인 `object` 함수는 받는 쪽 값을 읽지 않고 호출할 때 초기화함. 미리 읽으면 `init`이 인자보다 앞섬.
                    receiver && argument is IrGetObjectValue && expression.symbol.owner.isObjectStatic() ->
                        ({ argument.deepCopyWithSymbols() })
                    receiver -> readReceiverOnce(argument!!, parameters[i].type)
                    argument is IrVararg && expression.symbol.owner.hasJvmPolymorphicSignature() ->
                        readPolymorphicArguments(argument)
                    else -> readOnce(argument!!, parameters[i].type)
                }
            }
            reads.forEachIndexed { index, read -> expression.arguments[index] = read() }
            // 연산자 여럿이 같은 호출을 바꾸면 `if`가 겹겹이 쌓임. 바깥 `if`일수록 나중 연산자이고 순번이 큼.
            +targeting.fold<MutationOperator, IrExpression>(expression) { current, operator ->
                val index = mutantIndex(expression, operator.toString(), expression.symbol, positions.getValue(operator))
                if (operator == ConditionalBoundary && expression in originalCode.equivalentBoundaries) return@fold current
                val mutated = with(operator) { mutate(expression) { reads[it]() } }
                irIfThenElse(expression.type, isActive(index), mutated, current)
            }
        }
    }

    /**
     * `a && b`·`a || b`를 [ReplaceLogical]의 모양으로 바꿈.
     *
     * 다른 변이와 달리 피연산자를 미리 모두 계산하지 않음. `b`는 고른 연산자가 계산할 때만 돌아서 단락 평가와 그
     * 부작용·예외가 원래 연산자와 바꾼 연산자 각각과 같음.
     */
    override fun visitWhen(expression: IrWhen): IrExpression {
        markSubjectlessSwitch(expression)
        val literal = subjectlessSwitches[expression]
        val literalOwner = owners.lastOrNull()
        if (literal != null && literalOwner != null) return transformLiteralWhen(expression, literal, literalOwner)
        logicalChain(expression)?.let { return it }
        expression.transformChildrenVoid()
        val owner = owners.lastOrNull() ?: return expression
        val operands = logicalOperands(expression) ?: return expression
        val index = mutantIndex(expression, ReplaceLogical.toString(), call = null)
        if (expression in unreachable) return expression
        val builder = DeclarationIrBuilder(context, owner, expression.startOffset, expression.endOffset)
        val guardLeft = savedGuardLeft[expression]
        if (guardLeft != null) return with(builder) {
            // An enclosing enum when must still see the original operands as conditions/results.
            // Remember the left result only on the path that skips the right operand.
            val boolean = context.irBuiltIns.booleanType
            fun takeRight(left: Boolean) = irBlock(resultType = boolean) {
                +irSet(guardLeft, irBoolean(left))
                +if (left == operands.isOr) isActive(index) else irEquals(isActive(index), irFalse())
            }
            val evaluateRight = irIfThenElse(boolean, operands.left, takeRight(true), takeRight(false))
            irIfThenElse(boolean, evaluateRight, operands.right, irGet(guardLeft))
        }
        return builder.irBlock(resultType = expression.type) {
            val boolean = context.irBuiltIns.booleanType
            // `Boolean!`인 Java 값은 원래 조건으로 쓸 때처럼 여기서 풀려 널이면 NPE가 남.
            val left = irTemporary(operands.left.implicitCastIfNeededTo(boolean), irType = boolean)
            // `&&`는 왼쪽이 참일 때, `||`는 거짓일 때 오른쪽을 계산함. 변이체가 켜지면 반대가 됨.
            val sameAsActive = irEquals(irGet(left), isActive(index))
            +if (operands.isOr) irIfThenElse(expression.type, sameAsActive, operands.right, irGet(left))
            else irIfThenElse(expression.type, sameAsActive, irGet(left), operands.right)
        }
    }

    /**
     * 왼쪽으로 이어진 `a && b && c`·`a || b || c` 사슬을 재귀 없이 바꿈. 둘 이상 이어졌을 때만이고 아니면 null.
     *
     * 고리마다 [visitWhen]처럼 `t = 왼쪽; if (t == isMutantActive(id)) …`를 만들되, 한 블록 안에 임시 변수를 차례로 둬서
     * 고리 수만큼 깊어지지 않음. 번호를 매기는 순서와 피연산자를 계산하는 순서는 고리마다 재귀로 바꿀 때와 같음.
     */
    private fun logicalChain(expression: IrWhen): IrExpression? {
        val owner = owners.lastOrNull() ?: return null
        fun link(choice: IrWhen): ReplaceLogical.Operands? {
            markSubjectlessSwitch(choice)
            if (choice in subjectlessSwitches || choice in savedGuardLeft) return null
            return logicalOperands(choice)
        }
        val links = mutableListOf<IrWhen>()
        var current: IrExpression = expression
        while (current is IrWhen) {
            val operands = link(current) ?: break
            links += current
            current = operands.left
        }
        if (links.size < 2) return null
        links.reverse()
        val boolean = context.irBuiltIns.booleanType
        val builder = DeclarationIrBuilder(context, owner, expression.startOffset, expression.endOffset)
        return builder.irBlock(resultType = expression.type) {
            var value = ReplaceLogical.operands(links.first())!!.left.transform(this@MutationTransformer, null)
            for (choice in links) {
                val operands = ReplaceLogical.operands(choice)!!
                val right = operands.right.transform(this@MutationTransformer, null)
                val index = mutantIndex(choice, ReplaceLogical.toString(), call = null)
                value = if (choice in unreachable) {
                    // 원래 모양 그대로 두고 왼쪽만 앞 고리의 값으로 바꿈.
                    choice.branches[0].condition = value
                    if (operands.isOr) choice.branches[1].result = right else choice.branches[0].result = right
                    choice
                } else {
                    val left = irTemporary(value.implicitCastIfNeededTo(boolean), irType = boolean)
                    val sameAsActive = irEquals(irGet(left), isActive(index))
                    if (operands.isOr) irIfThenElse(choice.type, sameAsActive, right, irGet(left))
                    else irIfThenElse(choice.type, sameAsActive, irGet(left), right)
                }
            }
            +value
        }
    }

    /**
     * 반환값을 [ReturnOperator]의 상수로 바꿈. `return v`는 `return { val t = v; if (isMutantActive(id)) 상수 else t }`가 됨.
     *
     * 원래 식은 변이체가 켜져도 먼저 한 번 계산해서 부작용과 예외가 그대로임. 대상이 여럿이면 `if`가 겹치고 바깥일수록
     * 번호가 큼. 변이 지점인지는 안쪽을 바꾸기 전에 원래 식으로 가려서 [sizeOf]의 셈과 같음.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    override fun visitReturn(expression: IrReturn): IrExpression {
        val targeting = returnMutations(expression)
        val plan = suspendReturns[expression]
        // 안쪽 변이가 피연산자를 임시 변수로 바꾸기 전에 자리를 찾음.
        val position = returnPosition(expression)
        if (plan?.exclusion != null) {
            val column = file.fileEntry.getColumnNumber(position) + 1
            scope.add("suspend_return", file.fileEntry.name, lineOf(position), "column=$column", plan.exclusion)
        }
        val owner = owners.lastOrNull()
        val emitSuspend = owner != null && plan != null && targeting.isNotEmpty() && expression !in unreachable
        val arguments = if (emitSuspend && plan.shareArguments) {
            val call = expression.value as IrCall
            val builder = DeclarationIrBuilder(context, owner, call.startOffset, call.endOffset)
            builder.irBlock(resultType = context.irBuiltIns.unitType) {
                for ((i, argument) in call.arguments.withIndex()) {
                    if (argument != null) call.arguments[i] = irGet(irTemporary(argument))
                }
            }.statements
        } else emptyList()
        val original = if (emitSuspend && !plan.synchronous) {
            expression.value.deepCopyWithSymbols()
        } else null
        for (argument in arguments) argument.transformChildrenVoid()
        expression.transformChildrenVoid()
        if (owner == null || targeting.isEmpty()) return expression
        if (expression in unreachable) {
            targeting.forEach { mutantIndex(expression, it.toString(), call = null, position = position) }
            return expression
        }
        val target = expression.returnTargetSymbol.owner as IrSimpleFunction
        val type = target.returnType
        val value = expression.value
        val builder = DeclarationIrBuilder(context, owner, value.startOffset, value.endOffset)
        if (plan?.synchronous == true) {
            // A suspend return forwards an Object. A temporary of the declared Kotlin type can unbox it,
            // or insert a checkcast when the original returned an erased generic value unchanged.
            val marker = if (plan.preserveSuspensionMarker) {
                context.finderForSource(file).findProperties(COROUTINE_SUSPENDED).single().owner.getter!!.symbol
            } else null
            val select = if (marker == null) selectSuspendResult else selectSuspendResultKeepingMarker
            if (select == null) {
                missingRuntimeMethod(if (marker == null) SELECT_RESULT else SELECT_KEEPING_MARKER)
                return expression
            }
            expression.value = with(builder) {
                targeting.fold<ReturnOperator, IrExpression>(value) { current, operator ->
                    val id = mutantIndex(expression, operator.toString(), null, position)
                    irCall(select, type = type).apply {
                        typeArguments[0] = type
                        this.arguments[0] = current
                        this.arguments[1] = isActive(id)
                        this.arguments[2] = with(operator) { constant(type) }
                        if (marker != null) this.arguments[3] = irCall(marker)
                    }
                }
            }
            return expression
        }
        if (plan != null && original != null) {
            val ids = targeting.associateWith { mutantIndex(expression, it.toString(), null, position) }
            val result = plan.emit(context, builder, expression, original, target, ids, suspendHolder) { isActive(it) }
            return if (arguments.isEmpty()) result else builder.irBlock(resultType = expression.type) {
                arguments.forEach { +it }
                +result
            }
        }
        expression.value = builder.irBlock(resultType = type) {
            // Java가 돌려준 `Boolean!`·`@NotNull Integer` 같은 값은 원래 반환처럼 여기서 풀려, 널이면 변이체와 상관없이
            // NPE가 남.
            val original = irTemporary(value.implicitCastIfNeededTo(type), irType = type)
            +targeting.fold<ReturnOperator, IrExpression>(irGet(original)) { current, operator ->
                // 식 본문(`fun f() = a`)의 반환은 식 끝에 놓여서, 줄·열은 `return`이나 식이 시작하는 앞쪽 자리로 적음.
                val index = mutantIndex(expression, operator.toString(), call = null, position = position)
                irIfThenElse(type, isActive(index), with(operator) { constant(type) }, current)
            }
        }
        return expression
    }

    /**
     * [expression]의 반환값을 바꿀 연산자. `fun`으로 쓴 함수(지역·익명 함수 포함)와 직접 쓴 접근자의 반환만 바꿈.
     *
     * inline 람다 안의 `return`은 바깥 함수의 반환이라 바꿈. 람다의 마지막 식과 람다를 대상으로 하는 `return@label`,
     * 생성자, `tailrec` 함수, 컴파일러가 만든 함수(data class 멤버, 기본 접근자)는 바꾸지 않음. `Unit`·`Nothing`은 대상
     * 타입이 아님.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun returnMutations(expression: IrReturn): List<ReturnOperator> {
        // 반환값 변이는 그 식의 값을 바꾸므로, 억제한 식을 돌려주는 `return`도 바꾸지 않음(`= @Suppress("mutakt") (x - x)`).
        if (expression in skippedSites || expression.value in suppressedCode) return emptyList()
        if (expression.startOffset == UNDEFINED_OFFSET || expression.value.type.isNothing()) return emptyList()
        val target = expression.returnTargetSymbol.owner as? IrSimpleFunction ?: return emptyList()
        if (target.origin != IrDeclarationOrigin.DEFINED && target.origin != IrDeclarationOrigin.LOCAL_FUNCTION) return emptyList()
        // tailrec 함수의 반환값을 임시 변수에 담으면 재귀 호출이 꼬리 위치를 벗어나 루프로 바뀌지 않음. 변이체가 꺼져
        // 있어도 깊은 재귀가 StackOverflowError로 끝남.
        if (target.isTailrec) return emptyList()
        // `return 1 - 1`처럼 백엔드가 상수 하나로 접는 식은 접힌 값을 기준으로 같은 상수 변이체를 뺌. 접히는 식의 피연산자 변이체는 그대로임.
        // 갈래마다 따로 봐서 `if (x > 0) true else error("neg")`처럼 정상으로 끝나면 늘 그 상수인 반환도 뺌.
        // `return x - x` on a stable integer is always zero, so a ZeroReturn there is equivalent. Its ReplaceArithmetic is not.
        val operators = RETURN_OPERATORS.filter { operator ->
            // Only reachable alternatives can contribute a value. Keep IDs for wholly unreachable returns.
            val same = { value: IrExpression ->
                (value in unreachable && expression !in unreachable) || operator.alwaysEquals(constantValue(value) ?: value)
            }
            operator.targets(target.returnType) && !same(expression.value) && !completesOnlyWith(expression.value, same) &&
                !(operator === ZeroReturn && expression in originalCode.zeroReturns)
        }
        if (target.isSuspend && operators.isNotEmpty()) {
            val plan = suspendReturns.getOrPut(expression) { SuspendReturn.plan(expression.value, target) }
            if (plan.exclusion != null) return emptyList()
        }
        return operators
    }

    /**
     * [expression]이 변이할 `&&`·`||`이면 그 피연산자.
     *
     * 오른쪽에서 바깥 변수에 값을 넣어도 됨. Kotlin은 `a && b` 뒤 어느 쪽 갈래에서도 `b`가 돌았다고 보지 않아서, `b`에서만
     * 값을 넣은 변수는 그 뒤에 읽을 수 없음. 그래서 `b`를 건너뛰는 길이 늘어도 초기화하지 않은 변수를 읽지 않음.
     */
    private fun logicalOperands(expression: IrWhen): ReplaceLogical.Operands? {
        if (expression.startOffset == UNDEFINED_OFFSET || expression in generatedComparisons || expression in skippedSites) return null
        if (smartCasts.changesSmartCast(expression)) {
            recordSmartCast(expression, ReplaceLogical.toString())
            return null
        }
        return ReplaceLogical.operands(expression)
    }

    /**
     * [expression] 자리의 변이체 번호. 처음이면 [mutants]에 넣음. 같은 소스 자리를 복사한 식은 같은 번호를 받음.
     *
     * getLineNumber·getColumnNumber는 0부터 셈. 줄·열은 [pointPosition]이라 이항 연산자는 그 연산자 자리임. 번호를 가르는
     * 열쇠는 식의 범위라서 줄·열과 상관없음. [position]을 주면 줄·열만 그 자리로 적음.
     */
    private fun mutantIndex(
        expression: IrExpression, operator: String, call: IrSimpleFunctionSymbol?, position: Int = pointPosition(expression, operator),
    ): Int {
        val point = SourceMutation(file.fileEntry.name, expression.startOffset, expression.endOffset, operator, call)
        return sourceMutants.getOrPut(point) {
            val index = nextIndex++
            val line = file.fileEntry.getLineNumber(position) + 1
            val column = file.fileEntry.getColumnNumber(position) + 1
            mutants += Mutant("$module#$index", operator, file.fileEntry.name, line, column)
            index
        }
    }

    /**
     * 변이체의 줄·열로 적을 자리. 비교·산술·`==`·`&&`·`||`는 두 피연산자 사이에 쓴 연산자 자리임. `y * x + 1`의 두 연산이나
     * `a && b && c`의 두 `&&`처럼 왼쪽 피연산자가 같은 자리에서 시작해도 서로 다른 열이 됨. 소스에서 연산자를 찾지 못하면
     * 식이 시작하는 자리임.
     */
    private fun pointPosition(expression: IrExpression, operator: String): Int {
        if (operator !in BINARY_POINT_OPERATORS) return expression.startOffset
        val operands = binarySourceOperands(expression) ?: return expression.startOffset
        return writtenLogic.operatorOffset(operands.first.endOffset, minOf(operands.second.startOffset, expression.endOffset))
            ?: expression.startOffset
    }

    /** [GENERATED_GATE_NAME] 호출. [OversizedMethodFallback]이 바로 앞의 두 상수로 번호를 읽음. */
    private fun IrBuilderWithScope.isActive(index: Int) = irCall(isMutantActive).apply {
        arguments[0] = irString(module)
        arguments[1] = irInt(index)
    }

    /**
     * 연산자가 대상으로 삼는 호출인지. 소스 위치가 없거나 컴파일러가 만든 비교는 사용자가 쓴 것이 아니라 뺌. 크기 때문에
     * 뺄지는 보지 않음. 백엔드의 변환을 가르는 판단은 이것으로 해서 크기를 셀 때와 변환할 때가 같게 함.
     */
    private fun isCandidatePoint(call: IrCall): Boolean =
        call.startOffset != UNDEFINED_OFFSET && call !in generatedComparisons &&
            operators.any { it.targetsHere(call) }

    /** 이 파일에서 [call]이 이 연산자의 대상인지. 늘 같은 값을 내는 산술([sameArithmetic])은 뺌. */
    private fun MutationOperator.targetsHere(call: IrCall): Boolean =
        targets(call, context.irBuiltIns) && !(this == ReplaceArithmetic && call in sameArithmetic)

    /** 변이할 호출인지. [isCandidatePoint]이고 크기 상한 때문에 건너뛰기로 하지 않은 것. */
    private fun isMutationPoint(call: IrCall): Boolean = isCandidatePoint(call) && call !in skippedSites && smartCastOperator(call) == null

    /** 손으로 고친 소스에서 이 호출 뒤의 스마트 캐스트나 그에 따른 오버로드 선택이 달라질 수 있는지. */
    private fun smartCastOperator(call: IrCall): MutationOperator? {
        val operator = operators.firstOrNull {
            when (it) {
                RemoveBooleanNegation, NegateEquality, RemoveUnitCall -> it.targets(call, context.irBuiltIns)
                else -> false
            }
        } ?: return null
        if (smartCasts.changesSmartCast(call)) return operator
        return operator.takeIf { it != RemoveUnitCall && call.arguments.any(smartCasts::castedAt) }
    }

    /** 소스 위치가 있는 변이 후보만 호출자가 넘김. 복사된 식도 같은 소스 자리에는 한 번만 기록함. */
    private fun recordSmartCast(expression: IrExpression, name: String) {
        val point = SourceMutation(file.fileEntry.name, expression.startOffset, expression.endOffset, name, (expression as? IrCall)?.symbol)
        if (!smartCastRecords.add(point)) return
        val position = pointPosition(expression, name)
        val column = file.fileEntry.getColumnNumber(position) + 1
        scope.add("smart_cast_skipped", file.fileEntry.name, lineOf(position), name, "column=$column")
    }

    /** 반환 변이체의 줄·열로 적을 자리. 식 본문(`fun f() = a`)의 반환은 식 끝에 놓여서 식이 시작하는 자리로 적음. */
    private fun returnPosition(expression: IrReturn): Int {
        val start = sourceStart(expression.value)
        return if (start in 0 until expression.startOffset) start else expression.startOffset
    }

    /**
     * [value]의 소스가 시작하는 자리. K2는 `a.b()`·`a?.b()`를 `b` 자리에 두어서, 받는 쪽 사슬을 따라 내려가며 가장 앞의
     * 자리를 찾음. 첫 인자·`?.`·`?:`의 임시 변수·형 변환의 대상을 따라감. 식의 범위를 벗어난 자리는 보지 않음.
     */
    private fun sourceStart(value: IrExpression): Int {
        var start = value.startOffset
        var current: IrExpression? = value
        while (current != null) {
            if (current.startOffset in 0 until start && current.endOffset <= value.endOffset) start = current.startOffset
            current = when (current) {
                is IrFunctionAccessExpression -> current.arguments.firstOrNull()
                is IrGetField -> current.receiver
                is IrTypeOperatorCall -> current.argument
                is IrBlock -> (current.statements.firstOrNull() as? IrVariable)?.initializer
                    ?.takeIf { current.origin == IrStatementOrigin.SAFE_CALL || current.origin == IrStatementOrigin.ELVIS }
                else -> null
            }
        }
        return start
    }

    /**
     * [value]를 한 번만 계산해 두고, 그 값을 읽는 새 식을 만드는 함수를 돌려줌. 상수는 변수 없이 복사함.
     *
     * 임시 변수는 [parameterType]이 `Int` 같은 기본 타입이면 그 타입으로 둠. 실수 `==`의 `Double?`처럼 널도 받는
     * 기본 타입이면 값이 널일 수 없을 때만 `?`를 뗀 타입으로 둠. 그 밖에 `==`처럼 널도 받는 매개변수면 값의 타입을
     * 그대로 씀.
     *
     * Java가 돌려준 `Integer`는 원래 코드에서 계산 직후 `int`로 풀림. 널이면 거기서 NPE가 나고 다음 피연산자는
     * 돌지 않음. `@NotNull`이 붙은 `Integer`는 IR 타입이 `Int`여도 JVM에서는 박싱된 채임. 그래서 값의 타입으로는
     * 가를 수 없음. 실수 `==`는 백엔드가 널일 수 없는 피연산자만 이렇게 풀어서 `@NotNull`이 붙은 `Double`도 같음.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrStatementsBuilder<*>.readOnce(value: IrExpression, parameterType: IrType): () -> IrExpression {
        if (value is IrConst) return { value.deepCopyWithSymbols() }
        val type = when {
            parameterType.isPrimitiveType() -> parameterType
            parameterType.isNullablePrimitiveType() && !value.type.isNullable() -> parameterType.makeNotNull()
            else -> value.type
        }
        // Java 제네릭에서 온 @EnhancedNullability 실수는 단순 임시 변수만 두면 인라이너가 박싱된 매개변수로
        // 되돌릴 수 있음. 같은 타입으로의 숫자 변환은 값을 바꾸지 않으면서 여기서 unbox하도록 강제함.
        val unbox = type.isPrimitiveType() && value.type.hasAnnotation(JvmAnnotationNames.ENHANCED_NULLABILITY_ANNOTATION) &&
            (type.isDouble() || type.isFloat())
        val evaluated = if (unbox) {
            val conversion = type.getClass()!!.functions.single {
                it.name.asString() == if (type.isDouble()) "toDouble" else "toFloat"
            }
            irCall(conversion.symbol).apply { arguments[0] = value }
        } else value.implicitCastIfNeededTo(type)
        val temporary = irTemporary(evaluated, irType = type)
        return { irGet(temporary) }
    }

    /**
     * 받는 쪽 값을 [readOnce]처럼 한 번만 계산함. Java가 돌려준 값을 받는 쪽으로 쓰면 Kotlin은 널 검사(`IMPLICIT_NOTNULL`)를
     * 넣지 않고 호출 자체가 NPE를 냄. 인자보다 먼저 검사하지 않게 임시 변수는 널이 될 수 있는 원래 값으로 두고, 쓰는 자리에서
     * 같은 검사를 다시 붙임. 기본 타입은 원래 코드처럼 계산 직후 풀어서 unboxing이 같은 자리에서 NPE를 냄.
     */
    private fun IrStatementsBuilder<*>.readReceiverOnce(value: IrExpression, parameterType: IrType): () -> IrExpression {
        if (value !is IrTypeOperatorCall || value.operator != IrTypeOperator.IMPLICIT_NOTNULL) return readOnce(value, parameterType)
        if (parameterType.isPrimitiveType()) return readOnce(value.argument, parameterType)
        val temporary = irTemporary(value.argument, irType = value.argument.type)
        return {
            IrTypeOperatorCallImpl(value.startOffset, value.endOffset, value.type, IrTypeOperator.IMPLICIT_NOTNULL, value.typeOperand, irGet(temporary))
        }
    }

    /** Kotlin's PolymorphicSignatureLowering derives the JVM descriptor from the types inside this IrVararg. */
    private fun IrStatementsBuilder<*>.readPolymorphicArguments(arguments: IrVararg): () -> IrExpression {
        arguments.transformChildren(object : IrElementTransformerVoid() {
            override fun visitExpression(expression: IrExpression): IrExpression = readOnce(expression, expression.type)()
        }, null)
        return { arguments.deepCopyWithSymbols() }
    }

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrSimpleFunction.hasJvmPolymorphicSignature(): Boolean {
        if (!isExternal || parameters.size != 2 || parameters[1].varargElementType?.isNullableAny() != true) return false
        val receiver = parameters[0].takeIf { it.kind == IrParameterKind.DispatchReceiver }?.type?.getClass() ?: return false
        return receiver.isClassWithFqName(JAVA_METHOD_HANDLE_FQ_NAME) || receiver.isClassWithFqName(JAVA_VAR_HANDLE_FQ_NAME)
    }

    /** `object`(동반 객체 제외)의 `@JvmStatic` 함수. 호출이 static이라 받는 쪽 `INSTANCE`를 읽지 않음. */
    private fun IrSimpleFunction.isObjectStatic(): Boolean {
        val owner = parent as? IrClass ?: return false
        return owner.kind == ClassKind.OBJECT && !owner.isCompanion && hasAnnotation(JVM_STATIC)
    }
}

/** 소스에서 연산자를 찾을 두 피연산자. `a < b`가 `compareTo(a, b) < 0`으로 바뀌면 안쪽 호출을 따라감. */
internal fun binarySourceOperands(expression: IrExpression): Pair<IrExpression, IrExpression>? {
    if (expression is IrWhen) return ReplaceLogical.operands(expression)?.let { it.left to it.right }
    var call = expression as? IrCall ?: return null
    while (call.arguments.size == 2) {
        val left = call.arguments[0] ?: return null
        val right = call.arguments[1] ?: return null
        if (left.endOffset in 0..right.startOffset) return left to right
        call = left as? IrCall ?: return null
    }
    return null
}
