package dev.mutakt.compiler

import org.jetbrains.kotlin.backend.jvm.extensions.ClassGenerator
import org.jetbrains.kotlin.backend.jvm.extensions.ClassGeneratorExtension
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.ir.UNDEFINED_OFFSET
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.util.fileOrNull
import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.MethodVisitor
import org.jetbrains.org.objectweb.asm.Opcodes
import org.jetbrains.org.objectweb.asm.tree.AbstractInsnNode
import org.jetbrains.org.objectweb.asm.tree.ClassNode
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
import org.jetbrains.org.objectweb.asm.tree.TypeInsnNode
import org.jetbrains.org.objectweb.asm.tree.VarInsnNode
import java.io.File

/**
 * 외부 inline 본문까지 펼친 JVM 코드를 검사함. 64KB를 넘을 수 있으면 이미 컴파일된 원본 메서드로 되돌리고
 * 최종 카탈로그에서 사용처를 대조하도록 복원한 메서드와 ID를 기록함. 원본과 변이 컴파일은 같은 moduleName/옵션을 사용해야 함.
 */
internal class OversizedMethodFallback(
    private val originalRoots: List<File>,
    private val finalizer: MutationCatalogFinalizer?,
    private val messages: MessageCollector,
) : ClassGeneratorExtension {
    override fun generateClass(generator: ClassGenerator, declaration: IrClass?): ClassGenerator =
        object : ClassGenerator by generator {
            private var className = ""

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
                        if (ids.isEmpty() || size <= 65_535) {
                            method.accept(target)
                            return
                        }
                        val original = originalMethod(className, name, desc)
                        checkNotNull(original) {
                            "mutakt: oversized method $className.$name$desc has no matching original bytecode; " +
                                "compile the original sources first or suppress mutation of this function"
                        }
                        original.accept(target)
                        recordFallback(ids, "$className.$name$desc", size, declaration)
                    }
                }
            }
        }

    private fun recordFallback(ids: Set<String>, method: String, size: Long, declaration: IrFunction?) {
        val entry = declaration?.fileOrNull?.fileEntry
        val offset = declaration?.startOffset ?: UNDEFINED_OFFSET
        val line = if (entry != null && offset != UNDEFINED_OFFSET) entry.getLineNumber(offset) + 1 else 0
        val restored = RestoredMethod(method, entry?.name.orEmpty(), line, size, ids)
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

/** 호출 바로 앞의 모듈 문자열과 정수 번호. 라벨/줄 번호를 건너뛰지만 다른 연산을 넘어 추측하지 않음. */
internal fun mutantIds(method: MethodNode): Set<String> = method.instructions.asSequence().mapNotNull { node ->
    if (node !is MethodInsnNode || node.owner != "dev/mutakt/runtime/MutantSwitch" || node.name != GENERATED_GATE_NAME)
        return@mapNotNull null
    fun malformed(): Nothing = error("mutakt: cannot read generated mutation gate in ${method.name}${method.desc}")
    if (node.opcode != Opcodes.INVOKESTATIC || node.desc != "(Ljava/lang/String;I)Z") malformed()
    val index = node.previousInstruction() ?: malformed()
    val module = (index.previousInstruction() as? LdcInsnNode)?.cst as? String ?: malformed()
    val number = when (index) {
        is LdcInsnNode -> index.cst as? Int
        is IntInsnNode -> if (index.opcode == Opcodes.BIPUSH || index.opcode == Opcodes.SIPUSH) index.operand else null
        else -> if (index.opcode in Opcodes.ICONST_M1..Opcodes.ICONST_5) index.opcode - Opcodes.ICONST_0 else null
    } ?: malformed()
    "$module#$number"
}.toSet()

private fun AbstractInsnNode.previousInstruction(): AbstractInsnNode? =
    generateSequence(previous) { it.previous }.firstOrNull { it.opcode >= 0 }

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
