package dev.mutakt.compiler

import org.jetbrains.org.objectweb.asm.ConstantDynamic
import org.jetbrains.org.objectweb.asm.Handle
import org.jetbrains.org.objectweb.asm.Label
import org.jetbrains.org.objectweb.asm.Opcodes
import org.jetbrains.org.objectweb.asm.Type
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

    private fun MethodNode.marker(value: Int, name: String = "mark", desc: String = "(I)V") {
        visitInsn(value)
        visitMethodInsn(Opcodes.INVOKESTATIC, "kotlin/jvm/internal/InlineMarker", name, desc, false)
    }

    private fun MethodNode.delegate() {
        visitMethodInsn(Opcodes.INVOKESTATIC, "example/Target", "leaf", "($continuation)Ljava/lang/Object;", false)
    }

    private fun template(prefix: MethodNode.() -> Unit) = MethodNode().apply {
        prefix()
        visitVarInsn(Opcodes.ALOAD, 0)
        delegate()
        visitInsn(Opcodes.ARETURN)
    }

    @Test
    fun aTailCallMayForwardThroughAFunctionParameterOrACompilerMarkerPair() {
        val marked = MethodNode().apply {
            visitVarInsn(Opcodes.ALOAD, 1)
            marker(Opcodes.ICONST_0)
            delegate()
            marker(Opcodes.ICONST_1)
            visitInsn(Opcodes.ARETURN)
        }
        assertTrue(marked.isSuspendForwarder(1))
        assertFalse(marked.isSuspendForwarder(0))

        fun invoke(owner: String, name: String, desc: String) = MethodNode().apply {
            visitVarInsn(Opcodes.ALOAD, 0)
            visitVarInsn(Opcodes.ALOAD, 1)
            visitMethodInsn(Opcodes.INVOKEINTERFACE, owner, name, desc, true)
            visitInsn(Opcodes.ARETURN)
        }.isSuspendForwarder(1)
        val function = "kotlin/jvm/functions/Function1"
        val signature = "(Ljava/lang/Object;)Ljava/lang/Object;"
        assertTrue(invoke(function, "invoke", signature))
        assertFalse(invoke("example/Other", "invoke", signature))
        assertFalse(invoke(function, "other", signature))
        assertFalse(invoke(function, "invoke", "(Ljava/lang/Object;)Ljava/lang/String;"))
        assertFalse(template { marker(Opcodes.ICONST_2) }.isSuspendForwarder(0))
        assertFalse(template { marker(Opcodes.ICONST_0, "beforeInlineCall") }.isSuspendForwarder(0))
        assertFalse(template { marker(Opcodes.ICONST_0, desc = "(I)I") }.isSuspendForwarder(0))
        assertFalse(template { marker(Opcodes.ICONST_1) }.isSuspendForwarder(0))
    }

    @Test
    fun forwardingRejectsOtherUsesOfTheContinuationAndOtherReturnValues() {
        assertTrue(template {
            visitLabel(Label())
            visitInsn(Opcodes.NOP)
        }.isSuspendForwarder(0))
        assertFalse(template {
            visitVarInsn(Opcodes.ALOAD, 0)
            visitMethodInsn(Opcodes.INVOKESTATIC, "example/Probe", "record", "(Ljava/lang/Object;)V", false)
        }.isSuspendForwarder(0))
        assertFalse(template {
            val resume = Label()
            visitVarInsn(Opcodes.ALOAD, 1)
            visitJumpInsn(Opcodes.IFNULL, resume)
            visitVarInsn(Opcodes.ALOAD, 1)
            visitInsn(Opcodes.ARETURN)
            visitLabel(resume)
        }.isSuspendForwarder(0))
        assertFalse(template { visitVarInsn(Opcodes.RET, 1) }.isSuspendForwarder(0))
    }

    @Test
    fun aMarkerNeedsTheRightNameAndTheMatchingSideOfTheDelegate() {
        fun marked(name: String, value: Int) = MethodNode().apply {
            visitVarInsn(Opcodes.ALOAD, 0)
            marker(value, name)
            delegate()
            visitInsn(Opcodes.ARETURN)
        }.isSuspendForwarder(0)
        assertTrue(marked("mark", Opcodes.ICONST_0))
        assertFalse(marked("beforeInlineCall", Opcodes.ICONST_0))
        assertFalse(marked("mark", Opcodes.ICONST_1))
        assertTrue(template {
            visitLdcInsn("ok")
            visitMethodInsn(Opcodes.INVOKESTATIC, "kotlin/jvm/internal/Intrinsics", "checkNotNull", "(Ljava/lang/Object;)V", false)
        }.isSuspendForwarder(0))
    }

    @Test
    fun onlyStableReferencesMayBeMovedTogetherWithATailCall() {
        fun accepts(prefix: MethodNode.() -> Unit) = template(prefix).isSuspendForwarder(0)
        fun constant(value: Any) = accepts { visitLdcInsn(value); visitInsn(Opcodes.POP) }
        fun field(owner: String, desc: String) = accepts {
            visitFieldInsn(Opcodes.GETSTATIC, owner, "item", desc)
            visitInsn(Opcodes.POP)
        }
        fun call(owner: String, desc: String, name: String = "run") = accepts {
            visitMethodInsn(Opcodes.INVOKESTATIC, owner, name, desc, false)
        }
        val handle = Handle(Opcodes.H_INVOKESTATIC, "example/Bootstrap", "constant",
            "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/Object;", false)
        assertTrue(constant(100_000))
        assertTrue(constant(Type.getType("Ljava/lang/String;")))
        assertFalse(constant(Type.getType("[I")))
        assertFalse(constant(Type.getObjectType("example/Outer\$Nested")))
        assertFalse(constant(handle))
        assertFalse(constant(ConstantDynamic("wrapped", "Ljava/lang/Object;", handle)))
        assertTrue(field("example/State", "I"))
        assertFalse(field("example/File\$Mappings", "I"))
        assertFalse(field("example/State", "Lexample/Outer\$Nested;"))
        assertFalse(field("kotlin/coroutines/intrinsics/CoroutineSingletons", "Ljava/lang/Object;"))
        assertTrue(call("example/SourceKt\$mutakt", "()V"))
        assertFalse(call("example/File\$Local\$mutakt", "()V"))
        assertFalse(call("example/SourceKt", "()Lexample/File\$Local;"))
        assertFalse(call("kotlin/jvm/internal/Intrinsics", "()V", "needClassReification"))
        assertFalse(call("kotlin/coroutines/intrinsics/IntrinsicsKt", "()Ljava/lang/Object;", "getCOROUTINE_SUSPENDED"))
        assertFalse(call("example/Target", "()$continuation"))
    }

    @Test
    fun reificationMarkersMustMatchTheirNextInstruction() {
        fun accepts(kind: Int, literal: Type? = null, desc: String = "(ILjava/lang/String;)V") = template {
            if (literal == null) visitInsn(Opcodes.ACONST_NULL)
            visitInsn(kind)
            visitLdcInsn("T")
            visitMethodInsn(Opcodes.INVOKESTATIC, "kotlin/jvm/internal/Intrinsics", "reifiedOperationMarker", desc, false)
            if (literal == null) visitTypeInsn(Opcodes.INSTANCEOF, "java/lang/Object") else visitLdcInsn(literal)
            visitInsn(Opcodes.POP)
        }.isSuspendForwarder(0)
        val literal = Type.getType("Ljava/lang/Object;")
        assertTrue(accepts(Opcodes.ICONST_3))
        assertTrue(accepts(Opcodes.ICONST_4, literal))
        assertFalse(accepts(Opcodes.ICONST_3, literal))
        assertFalse(accepts(Opcodes.ICONST_4))
        assertFalse(accepts(Opcodes.ICONST_4, Type.getType("Ljava/lang/String;")))
        assertFalse(accepts(Opcodes.ICONST_2, literal))
        assertFalse(accepts(Opcodes.ICONST_4, literal, "(ILjava/lang/Object;)V"))
    }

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
