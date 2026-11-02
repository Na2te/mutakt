package dev.mutakt.compiler

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.UNDEFINED_OFFSET
import org.jetbrains.kotlin.ir.builders.IrStatementsBuilder
import org.jetbrains.kotlin.ir.builders.irBlock
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.builders.irIfThenElse
import org.jetbrains.kotlin.ir.builders.irInt
import org.jetbrains.kotlin.ir.builders.irString
import org.jetbrains.kotlin.ir.builders.irTemporary
import org.jetbrains.kotlin.ir.declarations.IrAnonymousInitializer
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrField
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.expressions.IrBlock
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.IrSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.util.functions
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import java.io.File

/** 런타임 모듈의 Java 클래스 `dev.mutakt.runtime.MutantSwitch`. 변이 지점마다 이 클래스의 [IS_MUTANT_ACTIVE]를 부르는 코드를 넣음. */
private val MUTANT_SWITCH = ClassId(FqName("dev.mutakt.runtime"), Name.identifier("MutantSwitch"))
private val IS_MUTANT_ACTIVE = Name.identifier("isMutantActive")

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
 * IR 트리를 돌며 변이 대상 호출을 `if (isMutantActive(id)) 바꾼 식 else 원래 식`으로 바꿔 넣음.
 *
 * 이렇게 모든 변이체를 한 빌드에 넣어 두는 방식을 mutant schemata라고 함. 변이체마다 다시 컴파일할 필요가
 * 없고, 테스트 JVM을 띄울 때 켤 변이체 번호만 넘김.
 *
 * 번호는 `<모듈 경로>#<순번>` 꼴이고 순번은 모듈 안에서 방문 순서대로 매김. 같은 소스를 다시 컴파일하면 같은 번호가
 * 나옴. 테스트 JVM 하나에 여러 모듈의 변이체가 함께 올라가므로, Gradle 플러그인이 모듈마다 고유한 경로를 [module]로 줌.
 */
class MutationTransformer(
    private val context: IrPluginContext,
    private val operators: List<MutationOperator>,
    private val module: String = "",
    private val excludedRoots: List<File> = emptyList(),
) : IrElementTransformerVoid() {
    private var nextIndex = 0
    private lateinit var file: IrFile
    private lateinit var isMutantActive: IrSimpleFunctionSymbol
    /** 지금까지 넣은 변이체. 변환이 끝나면 목록 파일로 씀. */
    val mutants = mutableListOf<Mutant>()

    // 지금 방문 중인 함수·프로퍼티 초기값·`init` 블록. 람다 안이면 람다가 맨 위임. 새로 만든 식과 임시 변수의 소속으로 씀.
    private val owners = ArrayDeque<IrSymbol>()

    // `?.`·`?:`를 풀면서 컴파일러가 만든 널 검사. 소스 위치는 있지만 사용자가 쓴 비교가 아니라 변이하지 않음.
    private val generatedNullChecks = mutableSetOf<IrExpression>()

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    override fun visitFile(declaration: IrFile): IrFile {
        // 생성기가 빌드 디렉터리에 쓴 소스처럼 사용자가 고칠 수 없는 파일은 건너뜀. 경로는 디렉터리 단위로 비교해서
        // `build`를 빼도 `build-logic`은 남음. Windows에서는 대소문자를 가리지 않음.
        if (excludedRoots.any { File(declaration.fileEntry.name).startsWith(it) }) return declaration
        file = declaration
        // 함수 심볼은 파일마다 그 파일이 보는 의존성에서 찾아야 함(K2 컴파일러 API의 요구). `findFunctions`는 Java static
        // 메서드를 찾지 못해서, 클래스를 찾아 그 안의 함수에서 고름.
        isMutantActive = context.finderForSource(declaration).findClass(MUTANT_SWITCH)?.functions
            ?.singleOrNull { it.owner.name == IS_MUTANT_ACTIVE }
            ?: error("mutakt: mutakt-runtime must be on the compile classpath")
        return super.visitFile(declaration)
    }

    override fun visitFunction(declaration: IrFunction): IrStatement {
        if (declaration.origin !in MUTABLE_ORIGINS) return declaration
        return inside(declaration.symbol) { super.visitFunction(declaration) }
    }

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    override fun visitField(declaration: IrField): IrStatement {
        // `const val`의 값은 컴파일할 때 정해져야 해서 실행 중에 고르는 식으로 바꿀 수 없음.
        if (declaration.correspondingPropertySymbol?.owner?.isConst == true) return declaration
        return inside(declaration.symbol) { super.visitField(declaration) }
    }

    override fun visitAnonymousInitializer(declaration: IrAnonymousInitializer): IrStatement =
        inside(declaration.symbol) { super.visitAnonymousInitializer(declaration) }

    private inline fun <T> inside(owner: IrSymbol, visit: () -> T): T {
        owners.addLast(owner)
        try {
            return visit()
        } finally {
            owners.removeLast()
        }
    }

    override fun visitBlock(expression: IrBlock): IrExpression {
        if (expression.origin == IrStatementOrigin.SAFE_CALL || expression.origin == IrStatementOrigin.ELVIS) {
            // 모양은 `{ val tmp = 왼쪽; when { tmp == null -> ...; else -> ... } }`임.
            (expression.statements.last() as? IrWhen)?.branches?.first()?.let { generatedNullChecks += it.condition }
        }
        return super.visitBlock(expression)
    }

    override fun visitCall(expression: IrCall): IrExpression {
        // 안쪽 호출부터 바꿈. `f(a < b)`라면 `a < b`가 먼저 바뀌고, 그 결과가 `f` 호출의 인자가 됨.
        expression.transformChildrenVoid()
        // 함수·프로퍼티 초기값·`init` 블록 밖(enum 항목의 인자 등)이나 걸러진 함수 안이면 건드리지 않음.
        val owner = owners.lastOrNull() ?: return expression
        // 소스 위치가 없는 호출은 컴파일러가 만든 것이라 건드리지 않음.
        if (expression.startOffset == UNDEFINED_OFFSET || expression in generatedNullChecks) return expression
        val targeting = operators.filter { it.targets(expression, context.irBuiltIns) }
        if (targeting.isEmpty()) return expression

        val builder = DeclarationIrBuilder(context, owner, expression.startOffset, expression.endOffset)
        return builder.irBlock(resultType = expression.type) {
            // 피연산자를 임시 변수에 한 번만 계산하고 비교만 갈래로 나눔. 갈래마다 피연산자를 복사하면 비교가 중첩될 때
            // 코드가 갈래 수의 거듭제곱으로 불어남.
            val reads = expression.arguments.map { readOnce(it!!) }
            reads.forEachIndexed { index, read -> expression.arguments[index] = read() }
            // 연산자 여럿이 같은 호출을 바꾸면 `if`가 겹겹이 쌓임. 바깥 `if`일수록 나중 연산자이고 순번이 큼.
            +targeting.fold<MutationOperator, IrExpression>(expression) { current, operator ->
                val mutated = with(operator) { mutate(expression) { reads[it]() } }
                // getLineNumber는 0부터 셈.
                val line = file.fileEntry.getLineNumber(expression.startOffset) + 1
                mutants += Mutant("$module#$nextIndex", operator.toString(), file.fileEntry.name, line)
                irIfThenElse(
                    expression.type,
                    irCall(isMutantActive).apply {
                        arguments[0] = irString(module)
                        arguments[1] = irInt(nextIndex++)
                    },
                    mutated,
                    current,
                )
            }
        }
    }

    /** [value]를 한 번만 계산해 두고, 그 값을 읽는 새 식을 만드는 함수를 돌려줌. 상수는 변수 없이 복사함. */
    private fun IrStatementsBuilder<*>.readOnce(value: IrExpression): () -> IrExpression {
        if (value is IrConst) return { value.deepCopyWithSymbols() }
        val temporary = irTemporary(value)
        return { irGet(temporary) }
    }
}
