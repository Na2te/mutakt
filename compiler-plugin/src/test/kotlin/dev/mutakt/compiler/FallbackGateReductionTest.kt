package dev.mutakt.compiler

import org.jetbrains.org.objectweb.asm.Opcodes
import org.jetbrains.org.objectweb.asm.tree.InsnNode
import org.jetbrains.org.objectweb.asm.tree.IntInsnNode
import org.jetbrains.org.objectweb.asm.tree.JumpInsnNode
import org.jetbrains.org.objectweb.asm.tree.LabelNode
import org.jetbrains.org.objectweb.asm.tree.LdcInsnNode
import org.jetbrains.org.objectweb.asm.tree.LookupSwitchInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodNode
import org.jetbrains.org.objectweb.asm.tree.TableSwitchInsnNode
import org.jetbrains.org.objectweb.asm.tree.TryCatchBlockNode
import org.jetbrains.org.objectweb.asm.tree.VarInsnNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

/**
 * 원본으로 되돌린 코드와 견줄 때 변이 게이트를 접는 [gatesOff]가, 컴파일러가 넣는 모양(`ldc 모듈; 정수 상수; 게이트; ifeq/ifne`이
 * 라벨 없이 붙은 것)만 접고 그 밖의 모양은 접지 않는지 봄. 접지 못하면 null이라 같다고 보지 않음.
 */
class FallbackGateReductionTest {
    private val gate = MethodInsnNode(Opcodes.INVOKESTATIC, "dev/mutakt/runtime/MutantSwitch", GENERATED_GATE_NAME, "(Ljava/lang/String;I)Z", false)

    private fun gateCall() = MethodInsnNode(gate.opcode, gate.owner, gate.name, gate.desc, false)

    /** `f(x) = if (gate) 1 else x` 모양. [number]가 게이트 번호를 쌓는 명령이고 [between]이 번호와 호출 사이에 낄 명령임. */
    private fun method(number: () -> org.jetbrains.org.objectweb.asm.tree.AbstractInsnNode, between: List<org.jetbrains.org.objectweb.asm.tree.AbstractInsnNode> = emptyList()): MethodNode {
        val original = LabelNode()
        return MethodNode(Opcodes.ASM9, Opcodes.ACC_STATIC, "f", "(I)I", null, null).apply {
            instructions.add(LdcInsnNode(":m"))
            instructions.add(number())
            between.forEach(instructions::add)
            instructions.add(gateCall())
            instructions.add(JumpInsnNode(Opcodes.IFEQ, original))
            instructions.add(InsnNode(Opcodes.ICONST_1))
            instructions.add(InsnNode(Opcodes.IRETURN))
            instructions.add(original)
            instructions.add(VarInsnNode(Opcodes.ILOAD, 0))
            instructions.add(InsnNode(Opcodes.IRETURN))
        }
    }

    private fun opcodes(method: MethodNode) = method.instructions.filter { it.opcode >= 0 }.map { it.opcode }

    @Test
    // Removing a jump to the next label must make progress even when the gate is the only branch.
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a gate with a constant number and no label in it is folded to the off path`() {
        for ((number, value) in listOf(
            IntInsnNode(Opcodes.BIPUSH, 7) to 7, IntInsnNode(Opcodes.SIPUSH, 300) to 300,
            InsnNode(Opcodes.ICONST_3) to 3, LdcInsnNode(70000) to 70000,
            InsnNode(Opcodes.ICONST_M1) to -1, InsnNode(Opcodes.ICONST_5) to 5,
        )) {
            val body = method({ number })
            assertEquals(setOf(":m#$value"), mutantIds(body))
            val reduced = gatesOff(body)
            assertNotNull(reduced)
            assertEquals(listOf(Opcodes.ILOAD, Opcodes.IRETURN), opcodes(reduced!!))
        }
    }

    @Test
    fun aJumpOverALiveNopSurvivesGateReduction() {
        val otherPath = LabelNode()
        val end = LabelNode()
        val body = MethodNode(Opcodes.ASM9, Opcodes.ACC_STATIC, "f", "(I)V", null, null).apply {
            instructions.add(VarInsnNode(Opcodes.ILOAD, 0))
            instructions.add(JumpInsnNode(Opcodes.IFEQ, otherPath))
            instructions.add(LdcInsnNode(":m"))
            instructions.add(InsnNode(Opcodes.ICONST_1))
            instructions.add(gateCall())
            instructions.add(JumpInsnNode(Opcodes.IFEQ, end))
            instructions.add(otherPath)
            instructions.add(InsnNode(Opcodes.NOP))
            instructions.add(end)
            instructions.add(InsnNode(Opcodes.RETURN))
        }
        // Another branch still enters the NOP. Dropping the jump would change the restored method's bytes.
        val reduced = checkNotNull(gatesOff(body))
        assertEquals(listOf(Opcodes.ILOAD, Opcodes.IFEQ, Opcodes.GOTO, Opcodes.NOP, Opcodes.RETURN), opcodes(reduced))
    }

    @Test
    fun aMethodWithoutCodeOrDeclaredExceptionsHasNoGatesToFold() {
        val method = MethodNode(Opcodes.ASM9, Opcodes.ACC_ABSTRACT, "read", "()V", null, null)
        method.exceptions = null
        assertEquals(0, checkNotNull(gatesOff(method)).instructions.size())
    }

    @Test
    fun inverseGateFallsThroughAndOtherBranchTestsAreRejected() {
        fun branch(opcode: Int): MethodNode {
            val method = method({ InsnNode(Opcodes.ICONST_2) })
            val jump = method.instructions.filterIsInstance<JumpInsnNode>().single()
            method.instructions.set(jump, JumpInsnNode(opcode, jump.label))
            return method
        }
        val original = branch(Opcodes.IFNE)
        assertEquals(listOf(Opcodes.ICONST_1, Opcodes.IRETURN), opcodes(checkNotNull(gatesOff(original))))
        assertEquals(setOf(":m#2"), mutantIds(original))
        assertNull(gatesOff(branch(Opcodes.IFLT)))
    }

    @Test
    fun aSharedCatchHandlerKeepsOnlyItsReachableProtectedRange() {
        val edited = LabelNode()
        val original = LabelNode()
        val end = LabelNode()
        val shared = LabelNode()
        val unused = LabelNode()
        val method = MethodNode(Opcodes.ASM9, Opcodes.ACC_STATIC, "divide", "(I)I", null, null).apply {
            instructions.add(LdcInsnNode(":m"))
            instructions.add(InsnNode(Opcodes.ICONST_1))
            instructions.add(gateCall())
            instructions.add(JumpInsnNode(Opcodes.IFEQ, original))
            for ((start, numerator) in listOf(edited to Opcodes.ICONST_2, original to Opcodes.ICONST_1)) {
                instructions.add(start)
                instructions.add(InsnNode(numerator))
                instructions.add(VarInsnNode(Opcodes.ILOAD, 0))
                instructions.add(InsnNode(Opcodes.IDIV))
                instructions.add(InsnNode(Opcodes.IRETURN))
            }
            instructions.add(end)
            for (handler in listOf(shared, unused)) {
                instructions.add(handler)
                instructions.add(InsnNode(Opcodes.POP))
                instructions.add(InsnNode(Opcodes.ICONST_M1))
                instructions.add(InsnNode(Opcodes.IRETURN))
            }
            tryCatchBlocks.add(TryCatchBlockNode(edited, original, shared, "java/lang/ArithmeticException"))
            tryCatchBlocks.add(TryCatchBlockNode(edited, original, unused, "java/lang/RuntimeException"))
            tryCatchBlocks.add(TryCatchBlockNode(original, end, shared, "java/lang/ArithmeticException"))
        }
        val reduced = checkNotNull(gatesOff(method))
        assertEquals(3, method.tryCatchBlocks.size)
        assertEquals(1, reduced.tryCatchBlocks.size)
        val region = reduced.tryCatchBlocks.single()
        assertEquals("java/lang/ArithmeticException", region.type)
        assertEquals(Opcodes.ICONST_1, region.start.next.opcode)
        assertEquals(Opcodes.IRETURN, region.end.previous.opcode)
        assertEquals(Opcodes.POP, region.handler.next.opcode)
        assertEquals(listOf(Opcodes.ICONST_1, Opcodes.ILOAD, Opcodes.IDIV, Opcodes.IRETURN,
            Opcodes.POP, Opcodes.ICONST_M1, Opcodes.IRETURN), opcodes(reduced))
    }

    @Test
    fun aProtectedGateCanDisappearWhileItsStartLabelStaysReachable() {
        val method = method({ InsnNode(Opcodes.ICONST_3) })
        val jump = method.instructions.filterIsInstance<JumpInsnNode>().single()
        val start = LabelNode()
        val end = LabelNode()
        val handler = LabelNode()
        method.instructions.insert(start)
        method.instructions.insert(jump, end)
        method.instructions.set(jump, JumpInsnNode(Opcodes.IFNE, jump.label))
        method.instructions.add(handler)
        method.instructions.add(InsnNode(Opcodes.ATHROW))
        method.tryCatchBlocks.add(TryCatchBlockNode(start, end, handler, null))

        val reduced = checkNotNull(gatesOff(method))
        assertEquals(0, reduced.tryCatchBlocks.size)
        assertEquals(listOf(Opcodes.ICONST_1, Opcodes.IRETURN), opcodes(reduced))

        // A NOP has opcode zero and occupies one byte. Unlike a label, it keeps the
        // range nonempty when comparing the exception table with the original.
        method.instructions.insertBefore(end, InsnNode(Opcodes.NOP))
        val padded = checkNotNull(gatesOff(method))
        assertEquals(1, padded.tryCatchBlocks.size)
        assertEquals(listOf(Opcodes.NOP, Opcodes.ICONST_1, Opcodes.IRETURN, Opcodes.ATHROW), opcodes(padded))
    }

    @Test
    fun onlyAStaticGateWithTheExpectedSignatureCanBeFolded() {
        for ((opcode, desc) in listOf(
            Opcodes.INVOKEVIRTUAL to gate.desc,
            Opcodes.INVOKESTATIC to "(Ljava/lang/String;J)Z",
        )) {
            val body = method({ InsnNode(Opcodes.ICONST_1) })
            val call = body.instructions.filterIsInstance<MethodInsnNode>().single()
            body.instructions.set(call, MethodInsnNode(opcode, gate.owner, gate.name, desc, false))
            assertThrows(IllegalStateException::class.java) { mutantIds(body) }
            assertNull(gatesOff(body))
        }
    }

    @Test
    fun malformedOperandsAndUnrelatedCallsDoNotTurnIntoMutationIds() {
        for (mask in listOf(emptyList(), listOf(InsnNode(Opcodes.ICONST_1)),
            listOf(InsnNode(Opcodes.ACONST_NULL), InsnNode(Opcodes.ICONST_1)),
            // Labels and line numbers may separate operands, but NOP is an intervening instruction.
            listOf(LdcInsnNode(":test"), InsnNode(Opcodes.NOP), InsnNode(Opcodes.ICONST_1)),
            listOf(LdcInsnNode(10), InsnNode(Opcodes.ICONST_1)))) {
            val body = method({ InsnNode(Opcodes.ICONST_1) })
            val call = body.instructions.filterIsInstance<MethodInsnNode>().single()
            body.instructions.remove(call.previous.previous)
            body.instructions.remove(call.previous)
            mask.forEach { body.instructions.insertBefore(call, it) }
            val error = assertThrows(IllegalStateException::class.java) { mutantIds(body) }
            assertEquals("mutakt: cannot read generated mutation gate in f(I)I", error.message)
            assertNull(gatesOff(body))
        }
        val body = method({ InsnNode(Opcodes.ICONST_1) })
        val call = body.instructions.filterIsInstance<MethodInsnNode>().single()
        call.name = "other"
        assertEquals(emptySet<String>(), mutantIds(body))
        assertNull(gatesOff(body))
        call.name = gate.name
        call.owner = "Other"
        assertEquals(emptySet<String>(), mutantIds(body))
        assertEquals(opcodes(body), opcodes(checkNotNull(gatesOff(body))))
    }

    @Test
    fun switchTargetsAndDefaultSurviveGateReduction() {
        for (table in listOf(true, false)) {
            val body = method({ InsnNode(Opcodes.ICONST_2) })
            val first = LabelNode()
            val second = LabelNode()
            val fallback = LabelNode()
            val switch = if (table) TableSwitchInsnNode(0, 1, fallback, first, second)
                else LookupSwitchInsnNode(fallback, intArrayOf(1, 500), arrayOf(first, second))
            body.instructions.apply {
                set(last, switch)
                for ((label, result) in listOf(first to Opcodes.ICONST_2, second to Opcodes.ICONST_3, fallback to Opcodes.ICONST_4)) {
                    add(label)
                    add(InsnNode(result))
                    add(InsnNode(Opcodes.IRETURN))
                }
            }
            assertEquals(listOf(Opcodes.ILOAD, switch.opcode, Opcodes.ICONST_2, Opcodes.IRETURN,
                Opcodes.ICONST_3, Opcodes.IRETURN, Opcodes.ICONST_4, Opcodes.IRETURN), opcodes(checkNotNull(gatesOff(body))))
        }
    }

    @Test
    fun nonIntegerGateOperandsCannotBeDecodedOrFolded() {
        for (value in listOf(LdcInsnNode("3"), IntInsnNode(Opcodes.NEWARRAY, Opcodes.T_INT), InsnNode(Opcodes.ACONST_NULL))) {
            val gate = method({ value })
            assertThrows(IllegalStateException::class.java) { mutantIds(gate) }
            assertNull(gatesOff(gate))
        }
    }

    @Test
    fun `a number that is not a constant or a label inside the gate is not folded`() {
        assertNull(gatesOff(method({ VarInsnNode(Opcodes.ILOAD, 0) })), "the number is read from a variable")
        assertNull(gatesOff(method({ LdcInsnNode("seven") })), "the number is a string")
        val labeled = method({ InsnNode(Opcodes.ICONST_2) }, listOf(LabelNode()))
        assertEquals(setOf(":m#2"), mutantIds(labeled))
        assertNull(gatesOff(labeled), "another jump or handler could enter between")
        val stray = MethodNode(Opcodes.ASM9, Opcodes.ACC_STATIC, "g", "()Z", null, null).apply {
            instructions.add(gateCall())
            instructions.add(InsnNode(Opcodes.IRETURN))
        }
        assertNull(gatesOff(stray), "a gate whose result is not a plain ifeq/ifne is left alone")
    }
}
