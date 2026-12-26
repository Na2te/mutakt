package dev.mutakt.compiler

import org.jetbrains.kotlin.backend.jvm.extensions.ClassGenerator
import org.jetbrains.kotlin.backend.jvm.extensions.ClassGeneratorExtension
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.codegen.optimization.OptimizationClassBuilder
import org.jetbrains.kotlin.codegen.optimization.OptimizationMethodVisitor
import org.jetbrains.kotlin.codegen.state.GenerationState
import org.jetbrains.kotlin.ir.UNDEFINED_OFFSET
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.util.fileOrNull
import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.Handle
import org.jetbrains.org.objectweb.asm.Type
import org.jetbrains.org.objectweb.asm.ClassWriter
import org.jetbrains.org.objectweb.asm.ConstantDynamic
import org.jetbrains.org.objectweb.asm.MethodTooLargeException
import org.jetbrains.org.objectweb.asm.tree.LabelNode
import org.jetbrains.org.objectweb.asm.MethodVisitor
import org.jetbrains.org.objectweb.asm.Opcodes
import org.jetbrains.org.objectweb.asm.tree.AbstractInsnNode
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import org.jetbrains.org.objectweb.asm.tree.FrameNode
import org.jetbrains.org.objectweb.asm.tree.IntInsnNode
import org.jetbrains.org.objectweb.asm.tree.LdcInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodNode
import org.jetbrains.org.objectweb.asm.tree.FieldInsnNode
import org.jetbrains.org.objectweb.asm.tree.IincInsnNode
import org.jetbrains.org.objectweb.asm.tree.InsnNode
import org.jetbrains.org.objectweb.asm.tree.InvokeDynamicInsnNode
import org.jetbrains.org.objectweb.asm.tree.JumpInsnNode
import org.jetbrains.org.objectweb.asm.tree.LookupSwitchInsnNode
import org.jetbrains.org.objectweb.asm.tree.MultiANewArrayInsnNode
import org.jetbrains.org.objectweb.asm.tree.TableSwitchInsnNode
import org.jetbrains.org.objectweb.asm.tree.TryCatchBlockNode
import org.jetbrains.org.objectweb.asm.tree.TypeInsnNode
import org.jetbrains.org.objectweb.asm.tree.VarInsnNode
import java.io.File

/**
 * 외부 inline 본문까지 펼친 JVM 코드를 검사함. 64KB를 넘을 수 있으면 이미 컴파일된 원본 메서드로 되돌리고
 * 최종 카탈로그에서 사용처를 대조하도록 복원한 메서드와 ID를 기록함. 원본과 변이 컴파일은 같은 moduleName/옵션을 사용해야 함.
 *
 * 이 생성기가 받는 코드는 Kotlin의 최적화 전이라 인라인 표지·임시 변수가 남아 최종 코드보다 훨씬 큼. 최적화 전 상한이 넘어도
 * [EmittedCode]가 Kotlin의 최적화를 사본에 돌려 최종 코드가 상한 안임을 보이면 되돌리지 않음.
 */
internal class OversizedMethodFallback(
    private val originalRoots: List<File>,
    private val finalizer: MutationCatalogFinalizer?,
    private val messages: MessageCollector,
) : ClassGeneratorExtension {
    override fun generateClass(generator: ClassGenerator, declaration: IrClass?): ClassGenerator {
        return object : ClassGenerator by generator {
            private var className = ""
            private val emitted by lazy { EmittedCode.below(generator) }

            override fun defineClass(version: Int, access: Int, name: String, signature: String?, superName: String, interfaces: Array<out String>) {
                className = name
                generator.defineClass(version, access, name, signature, superName, interfaces)
            }

            override fun newMethod(declaration: IrFunction?, access: Int, name: String, desc: String, signature: String?, exceptions: Array<out String>?): MethodVisitor {
                val target = generator.newMethod(declaration, access, name, desc, signature, exceptions)
                val method = MethodNode(Opcodes.ASM9, access, name, desc, signature, exceptions)
                return object : MethodVisitor(Opcodes.ASM9, method) {
                    override fun visitEnd() {
                        super.visitEnd()
                        val ids = mutantIds(method)
                        val size = maximumCodeSize(method)
                        if (ids.isEmpty() || size <= 65_535 || emitted?.fits(method, declaration) == true) {
                            method.accept(target)
                            return
                        }
                        val original = originalMethod(className, name, desc)
                        checkNotNull(original) {
                            "mutakt: oversized method $className.$name$desc has no matching original bytecode; " +
                                "compile the original sources first or suppress mutation of this function"
                        }
                        val owner = className
                        original.accept(target)
                        recordFallback(ids, "$className.$name$desc", size, declaration) { outputs ->
                            generatedReferenceProblem(owner, original, originalRoots, outputs)
                        }
                    }
                }
            }
        }
    }

    private fun recordFallback(
        ids: Set<String>, method: String, size: Long, declaration: IrFunction?,
        verify: (Map<String, ByteArray>) -> String?,
    ) {
        val entry = declaration?.fileOrNull?.fileEntry
        val offset = declaration?.startOffset ?: UNDEFINED_OFFSET
        val line = if (entry != null && offset != UNDEFINED_OFFSET) entry.getLineNumber(offset) + 1 else 0
        val restored = RestoredMethod(method, entry?.name.orEmpty(), line, size, ids, verify)
        // Report from one thread after codegen. A parallel backend can otherwise lose compiler messages.
        if (finalizer != null) finalizer.recordFallback(restored) else synchronized(messages) { restored.warn(messages) }
    }

    private fun originalMethod(owner: String, name: String, descriptor: String): MethodNode? {
        val file = originalRoots.asSequence().map { File(it, "$owner.class") }.firstOrNull { it.isFile } ?: return null
        val original = ClassNode(Opcodes.ASM9)
        // Kotlin의 출력 방문자가 스택 프레임을 다시 계산함. 원본 StackMapTable을 함께 넘기면 거부함.
        ClassReader(file.readBytes()).accept(original, ClassReader.SKIP_FRAMES)
        return original.methods.singleOrNull { it.name == name && it.desc == descriptor }
    }
}

/**
 * 이 생성기가 넘긴 메서드에 Kotlin이 클래스 파일을 쓰기 전에 돌리는 최적화(`OptimizationMethodVisitor`)를, 같은 [state]와 같은
 * 규칙으로 고른 필수 변환 여부로 사본에 돌려 최종 코드가 JVM 상한 안인지 봄. 실제 출력에는 원래 [MethodNode]를 그대로 넘겨
 * Kotlin이 같은 입력을 한 번 더 최적화함.
 *
 * 아래 빌더가 Kotlin의 `GenerationState`가 CLI와 Gradle 컴파일에 만드는 사슬(`ClassGeneratorAdapter` →
 * `ClassNameCollectionClassBuilder` → `OptimizationClassBuilder` → `BinaryClassWriter`)일 때만 만듦. 다른 플러그인의 생성기나 모르는 빌더가 끼면 그 단계가 코드를 바꿀 수 있어 null이고, 기존의
 * 최적화 전 상한으로만 판단함. 공개 API가 없는 연결은 리플렉션으로 읽으며, 읽지 못해도 null임.
 */
internal class EmittedCode private constructor(private val state: GenerationState) {
    /** 판단하지 못하면(최적화나 쓰기가 실패하면) false라 기존처럼 원본으로 되돌림. [method]는 바꾸지 않음. */
    fun fits(method: MethodNode, declaration: IrFunction?): Boolean = try {
        val mandatoryOnly = mandatoryOptimizationsOnly(declaration, method.name)
        val exceptions = method.exceptions?.toTypedArray()
        val optimized = MethodNode(Opcodes.ASM9, method.access, method.name, method.desc, method.signature, exceptions)
        method.instructions.resetLabels()
        method.accept(OptimizationMethodVisitor(optimized, mandatoryOnly, state, method.access, method.name, method.desc, method.signature, exceptions))
        fitsJvmCodeLimit(optimized)
    } catch (_: Exception) {
        false
    } finally {
        // accept는 라벨을 새로 만들지 않음. 사본이 남긴 라벨 연결을 끊어야 실제 출력이 자기 라벨을 만듦.
        method.instructions.resetLabels()
    }

    companion object {
        private const val ADAPTER = "org.jetbrains.kotlin.backend.jvm.extensions.ClassGeneratorAdapter"
        private const val NAME_COLLECTION = "org.jetbrains.kotlin.codegen.ClassNameCollectionClassBuilderFactory\$ClassNameCollectionClassBuilder"
        private const val CONCRETE = "org.jetbrains.kotlin.codegen.AbstractClassBuilder\$Concrete"
        private const val BINARY_WRITER = "org.jetbrains.kotlin.codegen.ClassBuilderFactories\$BinaryClassWriter"

        private fun readField(owner: Any, name: String): Any? =
            owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)

        fun below(generator: ClassGenerator, field: (Any, String) -> Any? = ::readField): EmittedCode? = try {
            var builder = if (generator.javaClass.name == ADAPTER) field(generator, "builder") else null
            if (builder?.javaClass?.name == NAME_COLLECTION) builder = field(builder, "delegate")
            val optimizer = builder as? OptimizationClassBuilder
            val base = optimizer?.delegate
            if (optimizer == null || base?.javaClass?.name != CONCRETE || base.visitor.javaClass.name != BINARY_WRITER) null
            else (field(optimizer, "generationState") as? GenerationState)?.let(::EmittedCode)
        } catch (_: ReflectiveOperationException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }
}

/**
 * [method]를 새 클래스에 써서 코드 길이가 JVM 상한(65,535바이트) 안인지 봄. 실제 클래스보다 짧게 재지 않도록 상수 풀 앞을 채워
 * 모든 `ldc`를 3바이트 `ldc_w`로 쓰게 하고, switch마다 정렬 바이트의 최댓값인 3바이트를 `nop`으로 앞에 둠. 그 밖의 명령 길이는 상수 풀과
 * 위치에 달려 있지 않음. 명령이 길어지면 분기 거리도 늘 뿐이라, 실제 클래스에서 `goto_w`로 늘어나는 분기는 여기서도 늘어남.
 */
internal fun fitsJvmCodeLimit(method: MethodNode): Boolean {
    val copy = MethodNode(Opcodes.ASM9, method.access, method.name, method.desc, method.signature, method.exceptions?.toTypedArray())
    method.instructions.resetLabels()
    method.accept(copy)
    method.instructions.resetLabels()
    for (node in copy.instructions.toArray()) {
        when (node) {
            // 프레임은 코드 길이에 들지 않음. 계산하지 않고 쓰는 이 클래스에는 맞지 않을 수 있어 뺌.
            is FrameNode -> copy.instructions.remove(node)
            is TableSwitchInsnNode, is LookupSwitchInsnNode -> repeat(3) { copy.instructions.insertBefore(node, InsnNode(Opcodes.NOP)) }
        }
    }
    val writer = ClassWriter(0)
    writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "dev/mutakt/CodeLength", null, "java/lang/Object", null)
    repeat(256) { writer.newUTF8("\u0000$it") }
    copy.accept(writer)
    writer.visitEnd()
    return try {
        writer.toByteArray()
        true
    } catch (_: MethodTooLargeException) {
        false
    }
}

/** 호출 바로 앞의 모듈 문자열과 정수 번호. 라벨/줄 번호를 건너뛰지만 다른 연산을 넘어 추측하지 않음. */
internal fun mutantIds(method: MethodNode): Set<String> = method.instructions.asSequence().mapNotNull { node ->
    if (node !is MethodInsnNode || node.owner != MUTANT_SWITCH_OWNER || node.name != GENERATED_GATE_NAME)
        return@mapNotNull null
    fun malformed() = IllegalStateException("mutakt: cannot read generated mutation gate in ${method.name}${method.desc}")
    if (!node.hasGateSignature()) throw malformed()
    val index = node.previousInstruction() ?: throw malformed()
    val module = (index.previousInstruction() as? LdcInsnNode)?.cst as? String ?: throw malformed()
    val number = intConstant(index) ?: throw malformed()
    "$module#$number"
}.toSet()

private fun AbstractInsnNode.previousInstruction(): AbstractInsnNode? =
    generateSequence(previous) { it.previous }.firstOrNull { it.opcode >= 0 }

private fun MethodInsnNode.hasGateSignature(): Boolean =
    opcode == Opcodes.INVOKESTATIC && desc == "(Ljava/lang/String;I)Z"

/** 상수 풀 인덱스·분기 거리·switch 정렬이 가장 큰 경우. ASM이 나중에 명령을 늘려도 이 상한을 넘지 않음. */
private fun maximumCodeSize(method: MethodNode): Long = method.instructions.asSequence().sumOf { instruction ->
    when (instruction) {
        is InsnNode -> 1L
        is IntInsnNode -> if (instruction.opcode == Opcodes.SIPUSH) 3L else 2L
        is VarInsnNode -> when {
            instruction.`var` < 4 && instruction.opcode != Opcodes.RET -> 1L
            instruction.`var` >= 256 -> 4L
            else -> 2L
        }
        is TypeInsnNode, is FieldInsnNode, is LdcInsnNode -> 3L
        is MethodInsnNode -> if (instruction.opcode == Opcodes.INVOKEINTERFACE) 5L else 3L
        is InvokeDynamicInsnNode -> 5L
        is JumpInsnNode -> if (instruction.opcode == Opcodes.GOTO || instruction.opcode == Opcodes.JSR) 5L else 8L
        is IincInsnNode -> if (instruction.`var` >= 256 || instruction.incr !in -128..127) 6L else 3L
        is TableSwitchInsnNode -> 16L + 4L * instruction.labels.size
        is LookupSwitchInsnNode -> 12L + 8L * instruction.labels.size
        is MultiANewArrayInsnNode -> 4L
        else -> { check(instruction.opcode < 0) { "Unknown JVM instruction: $instruction" }; 0L }
    }
}

/**
 * 원본에서 되돌린 [original]이 쓰는, 컴파일러가 만든 멤버·클래스(`f$lambda$1`, `Owner$f$1`, 지역 클래스, `$WhenMappings`)가
 * 변이한 출력에서도 원본과 같은 코드인지 확인하고, 아니면 이유를 돌려줌. 변이로 람다 같은 것이 늘거나 순서가 바뀌면 번호가
 * 밀려서, 이름만 믿고 원본 본문을 붙이면 다른 코드를 부름.
 *
 * 컴파일러가 만든 클래스는 원본 클래스 파일에서 합성(`ACC_SYNTHETIC`)이거나 `EnclosingMethod`가 있는 것(지역·익명·람다 클래스),
 * `$WhenMappings`로 가림. 어느 클래스가 부르든 같음. 멤버는 합성이거나 이름에 `$`가 든 것을 확인함. 같은지는 메서드 하나를
 * 새 `ClassWriter`에 그대로 써서 나온 바이트(줄 번호·프레임·지역 변수 이름만 뺌)를 견주고, 변이한 쪽이 변이 게이트를 품으면
 * 같다고 증명할 수 없어 같다고 보지 않음. 같은 것으로 확인된 코드가 다시 부르는 것도 끝까지 확인함. 정적 합성 필드는 값이
 * 초기화 코드에 달려 있어 그 클래스의 `<clinit>`까지 같아야 함. 다르면 멈춤. 그 밖의 사용자 함수는 이름이 안정적이라 보지 않음.
 */
internal fun generatedReferenceProblem(
    owner: String, original: MethodNode, originalRoots: List<File>, outputs: Map<String, ByteArray>,
): String? = GeneratedReferenceCheck(owner, originalRoots, outputs).check(original)

private class GeneratedReferenceCheck(private val root: String, private val originalRoots: List<File>, private val outputs: Map<String, ByteArray>) {
    private val originals = HashMap<String, ClassNode?>()
    private val finals = HashMap<String, ClassNode?>()
    private val visited = HashSet<String>()
    private var problem: String? = null

    fun check(original: MethodNode): String? {
        references(root, original, skip = original.name + original.desc)
        return problem
    }

    private fun read(bytes: ByteArray) =
        ClassNode(Opcodes.ASM9).also { ClassReader(bytes).accept(it, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES) }

    private fun original(name: String) = originals.getOrPut(name) {
        originalRoots.asSequence().map { File(it, "$name.class") }.firstOrNull { it.isFile }?.let { read(it.readBytes()) }
    }

    private fun final(name: String) = finals.getOrPut(name) { outputs["$name.class"]?.let(::read) }

    private fun fail(what: String, reason: String) {
        if (problem == null) problem = "$what, which $reason"
    }

    private val ClassNode.parents get() = listOfNotNull(superName) + interfaces

    private fun checkGeneratedClass(name: String) {
        val node = original(name) ?: return
        if ((node.access and Opcodes.ACC_SYNTHETIC) != 0 || node.outerClass != null || name.endsWith("\$WhenMappings")) {
            checkClass(node)
        }
    }

    /** [method]가 부르는 멤버와 그 설명자·예외 구간·상수에 나오는 클래스 가운데 컴파일러가 만든 것을 하나씩 확인함. */
    private fun references(current: String, method: MethodNode, skip: String? = null) {
        fun types(type: Type) {
            when (type.sort) {
                Type.OBJECT -> checkGeneratedClass(type.internalName)
                Type.ARRAY -> types(type.elementType)
                Type.METHOD -> { type.argumentTypes.forEach(::types); types(type.returnType) }
            }
        }
        fun internal(name: String) = types(if (name.startsWith("[")) Type.getType(name) else Type.getObjectType(name))
        fun member(owner: String, name: String, desc: String, isMethod: Boolean) {
            internal(owner)
            types(Type.getType(desc))
            if (owner.startsWith("[") || (owner == current && name + desc == skip)) return
            checkMember(owner, name, desc, isMethod)
        }
        fun handle(handle: Handle) = member(handle.owner, handle.name, handle.desc, handle.tag >= Opcodes.H_INVOKEVIRTUAL)
        fun constant(constant: Any?) {
            when (constant) {
                is Handle -> handle(constant)
                is Type -> types(constant)
                is ConstantDynamic -> {
                    types(Type.getType(constant.descriptor))
                    handle(constant.bootstrapMethod)
                    for (i in 0 until constant.bootstrapMethodArgumentCount) constant(constant.getBootstrapMethodArgument(i))
                }
            }
        }
        for (node in method.instructions) {
            if (problem != null) return
            when (node) {
                is MethodInsnNode -> member(node.owner, node.name, node.desc, true)
                is FieldInsnNode -> member(node.owner, node.name, node.desc, false)
                is TypeInsnNode -> internal(node.desc)
                is LdcInsnNode -> constant(node.cst)
                is MultiANewArrayInsnNode -> types(Type.getType(node.desc))
                is InvokeDynamicInsnNode -> {
                    types(Type.getMethodType(node.desc))
                    handle(node.bsm)
                    node.bsmArgs.forEach(::constant)
                }
            }
        }
        for (block in method.tryCatchBlocks) block.type?.let(::internal)
    }

    private fun checkMember(owner: String, name: String, desc: String, isMethod: Boolean) {
        val before = original(owner) ?: return
        if (!visited.add("$owner.$name$desc")) return
        if (isMethod) {
            val old = before.methods.singleOrNull { it.name == name && it.desc == desc }
                ?: return checkInherited(before, name, desc, isMethod)
            if ((old.access and Opcodes.ACC_SYNTHETIC) == 0 && '$' !in name) return
            val new = final(owner)?.methods?.singleOrNull { it.name == name && it.desc == desc }
                ?: return fail("method $owner.$name$desc", "is missing from the mutated class")
            if (sameCode(old, new, "method $owner.$name$desc")) references(owner, old)
            return
        }
        val field = before.fields.singleOrNull { it.name == name && it.desc == desc }
            ?: return checkInherited(before, name, desc, isMethod)
        val synthetic = (field.access and Opcodes.ACC_SYNTHETIC) != 0
        if (!synthetic && '$' !in name) return
        val after = final(owner) ?: return fail("class $owner", "is missing from the mutated output")
        val now = after.fields.singleOrNull { it.name == name && it.desc == desc }
        if (now == null || now.access != field.access || now.value != field.value) {
            return fail("field $owner.$name", "differs in the mutated class")
        }
        if (synthetic && (field.access and Opcodes.ACC_STATIC) != 0) {
            // 정적 합성 필드의 값은 클래스 초기화 코드가 정함.
            val old = before.methods.singleOrNull { it.name == "<clinit>" }
            val new = after.methods.singleOrNull { it.name == "<clinit>" }
            val initializer = "initializer of field $owner.$name"
            if (old == null) {
                if (new != null) fail(initializer, "is only present in the mutated class")
                return
            }
            if (new == null) return fail(initializer, "is missing from the mutated class")
            if (sameCode(old, new, initializer)) references(owner, old)
        }
    }

    // A symbolic reference can name the receiver class even when a parent declares the member.
    // A new declaration on the receiver would hide the original implementation.
    private fun checkInherited(before: ClassNode, name: String, desc: String, isMethod: Boolean) {
        val owner = before.name
        val after = final(owner) ?: return fail("class $owner", "is missing from the mutated output")
        val shadowed = if (isMethod) {
            after.methods.any { it.name == name && it.desc == desc }
        } else {
            after.fields.any { it.name == name && it.desc == desc }
        }
        if (shadowed || before.parents != after.parents) {
            return fail("inherited member $owner.$name$desc", "may resolve differently in the mutated class")
        }
        for (parent in before.parents) checkMember(parent, name, desc, isMethod)
    }

    private fun checkClass(before: ClassNode) {
        val name = before.name
        if (!visited.add(name)) return
        val after = final(name) ?: return fail("class $name", "is missing from the mutated output")
        // Keep the constant's type and nullability. A missing constant and the string "null" differ.
        fun fields(node: ClassNode) = node.fields.associate { (it.name to it.desc) to (it.access to it.value) }
        val methods = { node: ClassNode -> node.methods.map { it.name + it.desc }.sorted() }
        if (before.access != after.access || before.superName != after.superName || before.interfaces != after.interfaces ||
            fields(before) != fields(after) || methods(before) != methods(after)) {
            return fail("class $name", "is generated differently in the mutated output")
        }
        for (parent in before.parents) checkGeneratedClass(parent)
        for (method in before.methods) {
            val counterpart = after.methods.single { it.name == method.name && it.desc == method.desc }
            if (!sameCode(method, counterpart, "class $name method ${method.name}${method.desc}")) return
            references(name, method)
            if (problem != null) return
        }
    }

    private fun sameCode(old: MethodNode, new: MethodNode, what: String): Boolean {
        // 바이트가 그대로 같으면 끝임. 원본에 사용자가 직접 쓴 게이트가 있어도 여기서 같다고 확인됨.
        val expected = bytes(old)
        if (expected.contentEquals(bytes(new))) return true
        // 변이 게이트를 모두 꺼진 쪽으로 접고 닿을 수 없는 코드를 지운 모양이 원본과 바이트까지 같아야 같다고 봄. 원본에 게이트가
        // 있으면 어느 게이트가 변이가 넣은 것인지 가를 수 없어 접지 않음.
        val gated = { method: MethodNode -> method.instructions.any { it is MethodInsnNode && it.owner == MUTANT_SWITCH_OWNER } }
        if (gated(new) && !gated(old)) {
            val reduced = gatesOff(new)
            if (reduced == null) {
                fail(what, "is instrumented with mutants in a shape that cannot be reduced to the original code")
                return false
            }
            if (expected.contentEquals(bytes(reduced))) return true
        }
        fail(what, "is different code in the mutated class")
        return false
    }

    /** 메서드 하나를 새 `ClassWriter`에 써서 나온 바이트. 같은 명령·피연산자·분기·예외 구간이면 같은 바이트임. */
    private fun bytes(method: MethodNode): ByteArray {
        val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "S", null, "java/lang/Object", null)
        method.accept(writer)
        writer.visitEnd()
        return writer.toByteArray()
    }
}

private const val MUTANT_SWITCH_OWNER = "dev/mutakt/runtime/MutantSwitch"

/**
 * 변이 게이트(`ldc 모듈; 번호; invokestatic 게이트; ifeq/ifne`)를 모두 꺼진 쪽으로 접은 [method]의 사본. 게이트가 꺼져 있으면
 * `ifeq`는 늘 뛰고 `ifne`는 늘 떨어지므로 그렇게 바꾸고, 그 뒤 시작점에서 닿을 수 없는 명령과 닿을 수 없는 처리기, 바로 다음으로
 * 가는 `goto`를 지움. 모양이 이 패턴을 벗어난 게이트가 하나라도 있으면 null임.
 */
internal fun gatesOff(method: MethodNode): MethodNode? {
    val copy = MethodNode(Opcodes.ASM9, method.access, method.name, method.desc, method.signature, method.exceptions?.toTypedArray())
    method.accept(copy)
    for (node in copy.instructions.toArray()) {
        if (node !is MethodInsnNode || node.owner != MUTANT_SWITCH_OWNER) continue
        if (node.name != GENERATED_GATE_NAME || !node.hasGateSignature()) return null
        // 게이트 네 명령은 사이에 라벨 하나 없이 붙어 있어야 함. 라벨이 있으면 다른 분기나 예외 처리기가 중간으로 들어올 수 있음.
        val number = node.previous ?: return null
        val module = number.previous as? LdcInsnNode ?: return null
        val jump = node.next as? JumpInsnNode ?: return null
        if (module.cst !is String || intConstant(number) == null) return null
        when (jump.opcode) {
            Opcodes.IFEQ -> copy.instructions.insertBefore(module, JumpInsnNode(Opcodes.GOTO, jump.label))
            Opcodes.IFNE -> Unit
            else -> return null
        }
        for (gone in listOf(module, number, node, jump)) copy.instructions.remove(gone)
    }
    removeUnreachable(copy)
    return copy
}

private fun removeUnreachable(method: MethodNode) {
    val nodes = method.instructions.toArray()
    val reachable = BooleanArray(nodes.size)
    val work = ArrayDeque<Int>()
    fun reach(node: AbstractInsnNode) {
        val index = method.instructions.indexOf(node)
        if (!reachable[index]) { reachable[index] = true; work += index }
    }
    nodes.firstOrNull()?.let(::reach)
    val liveRegions = mutableSetOf<TryCatchBlockNode>()
    while (true) {
        while (work.isNotEmpty()) {
            val node = nodes[work.removeLast()]
            when {
                node is JumpInsnNode -> { reach(node.label); if (node.opcode != Opcodes.GOTO) node.next?.let(::reach) }
                node is TableSwitchInsnNode -> { reach(node.dflt); node.labels.forEach(::reach) }
                node is LookupSwitchInsnNode -> { reach(node.dflt); node.labels.forEach(::reach) }
                node.opcode == Opcodes.ATHROW || node.opcode in Opcodes.IRETURN..Opcodes.RETURN -> Unit
                else -> node.next?.let(::reach)
            }
        }
        // Several disjoint regions can share a handler. Reaching that handler through
        // one region does not keep the other regions (or their empty labels) alive.
        for (block in method.tryCatchBlocks) {
            if (block in liveRegions) continue
            val start = method.instructions.indexOf(block.start)
            val end = method.instructions.indexOf(block.end)
            if ((start until end).any { reachable[it] && nodes[it].opcode >= 0 }) {
                liveRegions += block
                reach(block.handler)
            }
        }
        if (work.isEmpty()) break
    }
    method.tryCatchBlocks.retainAll(liveRegions)
    for ((index, node) in nodes.withIndex()) if (!reachable[index] && node !is LabelNode) method.instructions.remove(node)
    var changed = true
    while (changed) {
        changed = false
        for (node in method.instructions.toArray()) {
            if (node !is JumpInsnNode || node.opcode != Opcodes.GOTO) continue
            var next = node.next
            while (next != null && next.opcode < 0) {
                if (next === node.label) { method.instructions.remove(node); changed = true; break }
                next = next.next
            }
        }
    }
}

/** 정수 하나만 쌓는 명령의 상수 값. 게이트 번호를 읽을 때와 접을 때 같은 규칙을 씀. */
private fun intConstant(node: AbstractInsnNode): Int? = when (node) {
    is IntInsnNode -> if (node.opcode == Opcodes.BIPUSH || node.opcode == Opcodes.SIPUSH) node.operand else null
    is LdcInsnNode -> node.cst as? Int
    else -> if (node.opcode in Opcodes.ICONST_M1..Opcodes.ICONST_5) node.opcode - Opcodes.ICONST_0 else null
}
