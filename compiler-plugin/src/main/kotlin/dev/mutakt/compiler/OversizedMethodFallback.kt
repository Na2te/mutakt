package dev.mutakt.compiler

import org.jetbrains.kotlin.backend.jvm.extensions.ClassGenerator
import org.jetbrains.kotlin.backend.jvm.extensions.ClassGeneratorExtension
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.ir.UNDEFINED_OFFSET
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.util.fileOrNull
import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.Handle
import org.jetbrains.org.objectweb.asm.Type
import org.jetbrains.org.objectweb.asm.ClassWriter
import org.jetbrains.org.objectweb.asm.ConstantDynamic
import org.jetbrains.org.objectweb.asm.tree.LabelNode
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
                        val owner = className
                        original.accept(target)
                        recordFallback(ids, "$className.$name$desc", size, declaration) { outputs ->
                            generatedReferenceProblem(owner, original, originalRoots, outputs)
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

    private fun isGenerated(name: String): Boolean = original(name)?.let {
        (it.access and Opcodes.ACC_SYNTHETIC) != 0 || it.outerClass != null || name.endsWith("\$WhenMappings")
    } == true

    /** [method]가 부르는 멤버와 그 설명자·예외 구간·상수에 나오는 클래스 가운데 컴파일러가 만든 것을 하나씩 확인함. */
    private fun references(current: String, method: MethodNode, skip: String? = null) {
        fun types(type: Type) {
            when (type.sort) {
                Type.OBJECT -> if (isGenerated(type.internalName)) checkClass(type.internalName)
                Type.ARRAY -> types(type.elementType)
                Type.METHOD -> { type.argumentTypes.forEach(::types); types(type.returnType) }
            }
        }
        fun internal(name: String) = types(if (name.startsWith("[")) Type.getType(name) else Type.getObjectType(name))
        fun member(owner: String, name: String, desc: String, isMethod: Boolean) {
            internal(owner)
            types(Type.getType(desc))
            if (owner.startsWith("[") || (owner == current && name + desc == skip)) return
            if (original(owner) != null && !isGenerated(owner)) checkMember(owner, name, desc, isMethod)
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
            val old = before.methods.singleOrNull { it.name == name && it.desc == desc } ?: return
            if ((old.access and Opcodes.ACC_SYNTHETIC) == 0 && '$' !in name) return
            val new = final(owner)?.methods?.singleOrNull { it.name == name && it.desc == desc }
                ?: return fail("method $owner.$name$desc", "is missing from the mutated class")
            if (sameCode(old, new, "method $owner.$name$desc")) references(owner, old)
            return
        }
        val field = before.fields.singleOrNull { it.name == name && it.desc == desc } ?: return
        val synthetic = (field.access and Opcodes.ACC_SYNTHETIC) != 0
        if (!synthetic && '$' !in name) return
        val now = final(owner)?.fields?.singleOrNull { it.name == name && it.desc == desc }
        if (now == null || now.access != field.access || now.value != field.value) {
            return fail("field $owner.$name", "differs in the mutated class")
        }
        if (synthetic && (field.access and Opcodes.ACC_STATIC) != 0) {
            // 정적 합성 필드의 값은 클래스 초기화 코드가 정함.
            val old = before.methods.singleOrNull { it.name == "<clinit>" } ?: return
            val new = final(owner)?.methods?.singleOrNull { it.name == "<clinit>" }
                ?: return fail("initializer of field $owner.$name", "is missing from the mutated class")
            if (sameCode(old, new, "initializer of field $owner.$name")) references(owner, old)
        }
    }

    private fun checkClass(name: String) {
        if (!visited.add(name)) return
        val before = original(name) ?: return
        val after = final(name) ?: return fail("class $name", "is missing from the mutated output")
        val fields = { node: ClassNode -> node.fields.map { "${it.name}:${it.desc}:${it.access}:${it.value}" }.sorted() }
        val methods = { node: ClassNode -> node.methods.map { it.name + it.desc }.sorted() }
        if (before.access != after.access || before.superName != after.superName || before.interfaces != after.interfaces ||
            fields(before) != fields(after) || methods(before) != methods(after)) {
            return fail("class $name", "is generated differently in the mutated output")
        }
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
        if (node.name != GENERATED_GATE_NAME || node.desc != "(Ljava/lang/String;I)Z") return null
        // 게이트 네 명령은 사이에 라벨 하나 없이 붙어 있어야 함. 라벨이 있으면 다른 분기나 예외 처리기가 중간으로 들어올 수 있음.
        val number = node.previous ?: return null
        val module = number.previous as? LdcInsnNode ?: return null
        val jump = node.next as? JumpInsnNode ?: return null
        if (module.cst !is String || !isIntConstant(number)) return null
        when (jump.opcode) {
            Opcodes.IFEQ -> copy.instructions.insertBefore(module, JumpInsnNode(Opcodes.GOTO, jump.label))
            Opcodes.IFNE -> Unit
            else -> return null
        }
        for (gone in listOf(module, number, node, jump)) copy.instructions.remove(gone)
    }
    if (copy.instructions.any { it is MethodInsnNode && it.owner == MUTANT_SWITCH_OWNER }) return null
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
        var grown = false
        for (block in method.tryCatchBlocks) {
            val start = method.instructions.indexOf(block.start)
            val end = method.instructions.indexOf(block.end)
            val handler = method.instructions.indexOf(block.handler)
            if (!reachable[handler] && (start until end).any { reachable[it] }) { reach(block.handler); grown = true }
        }
        if (!grown) break
    }
    for ((index, node) in nodes.withIndex()) if (!reachable[index] && node !is LabelNode) method.instructions.remove(node)
    method.tryCatchBlocks.removeAll { !reachable[nodes.indexOf(it.handler)] }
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

/** 값이 컴파일할 때 정해진 정수를 하나만 쌓는 명령인지. */
private fun isIntConstant(node: AbstractInsnNode): Boolean = when (node) {
    is IntInsnNode -> node.opcode == Opcodes.BIPUSH || node.opcode == Opcodes.SIPUSH
    is LdcInsnNode -> node.cst is Int
    else -> node.opcode in Opcodes.ICONST_M1..Opcodes.ICONST_5
}
