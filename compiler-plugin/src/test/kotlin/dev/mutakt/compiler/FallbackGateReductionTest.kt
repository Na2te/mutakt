package dev.mutakt.compiler

import org.jetbrains.org.objectweb.asm.Opcodes
import org.jetbrains.org.objectweb.asm.tree.InsnNode
import org.jetbrains.org.objectweb.asm.tree.IntInsnNode
import org.jetbrains.org.objectweb.asm.tree.JumpInsnNode
import org.jetbrains.org.objectweb.asm.tree.LabelNode
import org.jetbrains.org.objectweb.asm.tree.LdcInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodNode
import org.jetbrains.org.objectweb.asm.tree.VarInsnNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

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
    fun `a gate with a constant number and no label in it is folded to the off path`() {
        for (number in listOf({ IntInsnNode(Opcodes.BIPUSH, 7) }, { IntInsnNode(Opcodes.SIPUSH, 300) }, { InsnNode(Opcodes.ICONST_3) }, { LdcInsnNode(70000) })) {
            val reduced = gatesOff(method(number))
            assertNotNull(reduced)
            assertEquals(listOf(Opcodes.ILOAD, Opcodes.IRETURN), opcodes(reduced!!))
        }
    }

    @Test
    fun `a number that is not a constant or a label inside the gate is not folded`() {
        assertNull(gatesOff(method({ VarInsnNode(Opcodes.ILOAD, 0) })), "the number is read from a variable")
        assertNull(gatesOff(method({ LdcInsnNode("seven") })), "the number is a string")
        assertNull(gatesOff(method({ InsnNode(Opcodes.ICONST_2) }, listOf(LabelNode()))), "another jump or handler could enter between")
        val stray = MethodNode(Opcodes.ASM9, Opcodes.ACC_STATIC, "g", "()Z", null, null).apply {
            instructions.add(gateCall())
            instructions.add(InsnNode(Opcodes.IRETURN))
        }
        assertNull(gatesOff(stray), "a gate whose result is not a plain ifeq/ifne is left alone")
    }
}
