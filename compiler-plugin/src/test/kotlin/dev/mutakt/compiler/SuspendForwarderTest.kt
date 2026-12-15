package dev.mutakt.compiler

import org.jetbrains.org.objectweb.asm.Opcodes
import org.jetbrains.org.objectweb.asm.tree.LabelNode
import org.jetbrains.org.objectweb.asm.tree.MethodNode
import org.jetbrains.org.objectweb.asm.tree.TryCatchBlockNode
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SuspendForwarderTest {
    private val owner = "kotlin/coroutines/jvm/internal/TailCallAsyncStackTraceEntryKt"
    private val continuation = "Lkotlin/coroutines/Continuation;"
    private val descriptor = "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;I[Ljava/lang/Object;$continuation)$continuation"

    // Exercise both compiler builds even when the compiler used by this suite emits no wrapper.
    private fun forwarder(
        wrapper: String = owner,
        name: String = "wrapContinuation",
        desc: String = descriptor,
        invoke: Int = Opcodes.INVOKESTATIC,
        load: Int = Opcodes.ALOAD,
        slot: Int = 0,
        before: MethodNode.() -> Unit = {},
        after: MethodNode.() -> Unit = {},
    ) = MethodNode().apply {
        for (s in listOf("example.C", "forward", "Source.kt")) visitLdcInsn(s)
        visitInsn(Opcodes.ICONST_1)
        visitInsn(Opcodes.ACONST_NULL)
        visitVarInsn(load, slot)
        before()
        visitMethodInsn(invoke, wrapper, name, desc, false)
        after()
        visitMethodInsn(Opcodes.INVOKESTATIC, "example/Target", "leaf", "($continuation)Ljava/lang/Object;", false)
        visitInsn(Opcodes.ARETURN)
    }

    @Test
    fun `only the compiler stack trace helper can intervene in a continuation handoff`() {
        assertTrue(forwarder().isSuspendForwarder(0))
        // A MethodNode built by the class reader has an empty handler list even without a try block.
        assertTrue(forwarder().apply { tryCatchBlocks = mutableListOf() }.isSuspendForwarder(0))
        assertFalse(forwarder(invoke = Opcodes.INVOKEVIRTUAL).isSuspendForwarder(0))
        assertFalse(forwarder(wrapper = "example/Other").isSuspendForwarder(0))
        assertFalse(forwarder(name = "customWrapper").isSuspendForwarder(0))
        assertFalse(forwarder(desc = "($continuation)$continuation").isSuspendForwarder(0))
        assertFalse(forwarder(slot = 1).isSuspendForwarder(0))
        assertFalse(forwarder(load = Opcodes.ILOAD).isSuspendForwarder(0))
        assertFalse(forwarder(before = { visitInsn(Opcodes.NOP) }).isSuspendForwarder(0))
        assertFalse(forwarder(after = { visitInsn(Opcodes.NOP) }).isSuspendForwarder(0))
        val guarded = forwarder().apply {
            val start = LabelNode()
            val handler = LabelNode()
            instructions.insert(start)
            instructions.add(handler)
            visitInsn(Opcodes.ATHROW)
            tryCatchBlocks = mutableListOf(TryCatchBlockNode(start, handler, handler, "java/lang/Throwable"))
        }
        assertFalse(guarded.isSuspendForwarder(0))
    }

    @Test
    fun `an inline marker cannot split a stack trace wrapper from its load or delegate`() {
        // A plain handoff allows this marker. The wrapper is recognized only in the exact JVM sequence.
        val mark: MethodNode.() -> Unit = {
            visitInsn(Opcodes.ICONST_0)
            visitMethodInsn(Opcodes.INVOKESTATIC, "kotlin/jvm/internal/InlineMarker", "mark", "(I)V", false)
        }
        assertFalse(forwarder(before = mark).isSuspendForwarder(0))
        assertFalse(forwarder(after = mark).isSuspendForwarder(0))
    }
}
