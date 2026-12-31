package dev.mutakt.compiler

import org.jetbrains.org.objectweb.asm.ConstantDynamic
import org.jetbrains.org.objectweb.asm.Handle
import org.jetbrains.org.objectweb.asm.Label
import org.jetbrains.org.objectweb.asm.Opcodes
import org.jetbrains.org.objectweb.asm.Type
import org.jetbrains.org.objectweb.asm.tree.LabelNode
import org.jetbrains.org.objectweb.asm.tree.MethodNode
import org.jetbrains.org.objectweb.asm.tree.TryCatchBlockNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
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
    fun aZeroArgumentBeforeTheContinuationIsPartOfTheForwardedCall() {
        val body = MethodNode().apply {
            visitInsn(Opcodes.ICONST_0)
            visitVarInsn(Opcodes.ALOAD, 0)
            visitMethodInsn(Opcodes.INVOKESTATIC, "example/Target", "read", "(I$continuation)Ljava/lang/Object;", false)
            visitInsn(Opcodes.ARETURN)
        }
        assertTrue(body.isSuspendForwarder(0))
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
    fun aTrailingMarkerMustBelongToTheDelegateWhoseResultIsReturned() {
        fun marked(before: MethodNode.() -> Unit = {}, after: MethodNode.() -> Unit = {}) = MethodNode().apply {
            visitVarInsn(Opcodes.ALOAD, 0)
            delegate()
            before()
            marker(Opcodes.ICONST_1)
            after()
            visitInsn(Opcodes.ARETURN)
        }.isSuspendForwarder(0)

        assertTrue(marked())
        assertFalse(marked(before = { visitInsn(Opcodes.NOP) }))
        assertFalse(marked(after = { visitInsn(Opcodes.NOP) }))
        assertFalse(marked(after = { marker(Opcodes.ICONST_1) }))
        // A stray end marker must also be rejected when no return follows it.
        assertFalse(template { marker(Opcodes.ICONST_1) }.isSuspendForwarder(0))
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

    @Test
    fun bothTheEntryPointAndInlineCopyMustBeSafeForTheCaller() {
        val desc = "($continuation)Ljava/lang/Object;"
        fun body(name: String = "read", flags: Int = Opcodes.ACC_STATIC, emit: MethodNode.() -> Unit) =
            MethodNode(Opcodes.ASM9, flags, name, desc, null, null).apply(emit)
        fun classify(vararg nodes: MethodNode) = classifySuspendBody(nodes.toList(), "read", 0)
        val immediate = body { visitLdcInsn("done"); visitInsn(Opcodes.ARETURN) }
        val forward = body { visitVarInsn(Opcodes.ALOAD, 0); delegate(); visitInsn(Opcodes.ARETURN) }
        val copy = body("read\$\$forInline") {
            visitVarInsn(Opcodes.ALOAD, 0)
            marker(Opcodes.ICONST_0)
            delegate()
            marker(Opcodes.ICONST_1)
            visitInsn(Opcodes.ARETURN)
        }
        assertEquals(InlineBody.IMMEDIATE, classify(immediate))
        assertEquals(InlineBody.FORWARDER, classify(forward, copy))
        assertNull(classify(copy))
        assertNull(classify(immediate, copy))
        assertNull(classify(body { }))
        assertNull(classify(body(flags = Opcodes.ACC_PUBLIC) { visitLdcInsn("done"); visitInsn(Opcodes.ARETURN) }))
        assertNull(classify(body {
            visitMethodInsn(Opcodes.INVOKESTATIC, "kotlin/jvm/internal/NON_LOCAL_RETURN", "read", "()V", false)
            visitLdcInsn("done")
            visitInsn(Opcodes.ARETURN)
        }))
    }

    @Test
    fun onlyAnExactMarkerAndSelectorPairCanStillCompleteImmediately() {
        val producer = "kotlin/coroutines/intrinsics/IntrinsicsKt"
        val runtime = "dev/mutakt/runtime/MutantSwitch"
        val signature = "(Ljava/lang/Object;ZLjava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
        fun result(
            owner: String = producer, get: Int = Opcodes.INVOKESTATIC, type: String = "()Ljava/lang/Object;",
            target: String = runtime, call: Int = Opcodes.INVOKESTATIC,
            name: String = "selectSuspendResultKeepingMarker", desc: String = signature, separate: Boolean = false,
        ): InlineBody? {
            val method = MethodNode(Opcodes.ASM9, Opcodes.ACC_STATIC, "read", "($continuation)Ljava/lang/Object;", null, null).apply {
                visitLdcInsn("value")
                visitInsn(Opcodes.ICONST_1)
                visitInsn(Opcodes.ACONST_NULL)
                visitMethodInsn(get, owner, "getCOROUTINE_SUSPENDED", type, false)
                if (separate) visitLabel(Label())
                visitMethodInsn(call, target, name, desc, false)
                visitInsn(Opcodes.ARETURN)
            }
            return classifySuspendBody(listOf(method), "read", 0)
        }
        assertEquals(InlineBody.IMMEDIATE, result())
        assertNull(result(separate = true))
        assertNull(result(owner = "example/IntrinsicsKt"))
        assertNull(result(get = Opcodes.INVOKEVIRTUAL))
        assertNull(result(type = "()Ljava/lang/String;"))
        assertNull(result(call = Opcodes.INVOKEVIRTUAL))
        assertNull(result(target = "example/Other"))
        assertNull(result(name = "selectSuspendResult"))
        assertNull(result(desc = "(Ljava/lang/Object;)Ljava/lang/Object;"))
    }

    @Test
    fun theDelegateMustReadTheCallerSlotAndReturnItsResultUnchanged() {
        fun accepts(body: MethodNode.() -> Unit) = MethodNode().apply(body).isSuspendForwarder(0)
        assertFalse(accepts { visitInsn(Opcodes.ACONST_NULL); delegate(); visitInsn(Opcodes.ARETURN) })
        assertFalse(accepts { visitVarInsn(Opcodes.ALOAD, 2); delegate(); visitInsn(Opcodes.ARETURN) })
        assertFalse(accepts { visitVarInsn(Opcodes.ASTORE, 0); delegate(); visitInsn(Opcodes.ARETURN) })
        assertFalse(accepts { visitVarInsn(Opcodes.ALOAD, 0); delegate(); visitInsn(Opcodes.POP); visitInsn(Opcodes.RETURN) })
        assertFalse(accepts { visitVarInsn(Opcodes.ALOAD, 0); delegate() })
        assertFalse(accepts { visitVarInsn(Opcodes.ALOAD, 0); delegate(); marker(Opcodes.ICONST_1); visitLabel(Label()); visitInsn(Opcodes.ARETURN) })
        assertFalse(accepts { visitVarInsn(Opcodes.ALOAD, 0); marker(Opcodes.ICONST_0); visitLabel(Label()); delegate(); visitInsn(Opcodes.ARETURN) })
        assertFalse(accepts { visitJumpInsn(Opcodes.JSR, Label()) })
    }

    @Test
    fun aMemberCallCannotActAsACompilerInlineMarker() {
        fun marked(opcode: Int) = MethodNode().apply {
            visitVarInsn(Opcodes.ALOAD, 0)
            visitInsn(Opcodes.ICONST_0)
            visitMethodInsn(opcode, "kotlin/jvm/internal/InlineMarker", "mark", "(I)V", false)
            delegate()
            visitInsn(Opcodes.ARETURN)
        }.isSuspendForwarder(0)
        assertTrue(marked(Opcodes.INVOKESTATIC))
        assertFalse(marked(Opcodes.INVOKEVIRTUAL))
    }

    @Test
    fun reifiedChecksRequireAStaticMarkerAndLiteralTypeParameterName() {
        fun accepts(opcode: Int, argument: MethodNode.() -> Unit) = template {
            visitInsn(Opcodes.ACONST_NULL)
            visitInsn(Opcodes.ICONST_3)
            argument()
            visitMethodInsn(opcode, "kotlin/jvm/internal/Intrinsics", "reifiedOperationMarker", "(ILjava/lang/String;)V", false)
            visitTypeInsn(Opcodes.INSTANCEOF, "java/lang/Object")
            visitInsn(Opcodes.POP)
        }.isSuspendForwarder(0)
        assertTrue(accepts(Opcodes.INVOKESTATIC) { visitLdcInsn("T") })
        assertFalse(accepts(Opcodes.INVOKEVIRTUAL) { visitLdcInsn("T") })
        assertFalse(accepts(Opcodes.INVOKESTATIC) { visitVarInsn(Opcodes.ALOAD, 1) })
        assertFalse(accepts(Opcodes.INVOKESTATIC) { visitLdcInsn(1) })
    }

    @Test
    fun truncatedAndMisplacedMarkersCannotProveTailDelegation() {
        fun accepts(body: MethodNode.() -> Unit) = MethodNode().apply(body).isSuspendForwarder(0)
        fun MethodNode.mark() = visitMethodInsn(Opcodes.INVOKESTATIC, "kotlin/jvm/internal/InlineMarker", "mark", "(I)V", false)
        fun MethodNode.reify() = visitMethodInsn(Opcodes.INVOKESTATIC, "kotlin/jvm/internal/Intrinsics", "reifiedOperationMarker",
            "(ILjava/lang/String;)V", false)
        assertFalse(accepts { mark() })
        assertFalse(accepts { marker(Opcodes.ICONST_0) })
        assertFalse(accepts { marker(Opcodes.ICONST_1) })
        assertFalse(accepts { visitInsn(Opcodes.ICONST_3); visitLdcInsn("T"); reify() })
        assertFalse(accepts { visitInsn(Opcodes.ICONST_4); visitLdcInsn("T"); reify() })
        assertFalse(accepts { visitLdcInsn("T"); reify() })
        assertFalse(accepts { reify() })
        assertFalse(accepts { visitVarInsn(Opcodes.ALOAD, 0); delegate(); marker(Opcodes.ICONST_1) })
        assertFalse(accepts { visitVarInsn(Opcodes.ALOAD, 0); delegate(); marker(Opcodes.ICONST_0); visitInsn(Opcodes.ARETURN) })
        assertFalse(accepts { visitInsn(Opcodes.ACONST_NULL); marker(Opcodes.ICONST_1); visitInsn(Opcodes.ARETURN) })
        assertFalse(accepts { visitMethodInsn(Opcodes.INVOKEVIRTUAL, "kotlin/jvm/functions/Function0", "invoke", "()Ljava/lang/Object;", false) })
        assertTrue(template { visitIincInsn(2, 1) }.isSuspendForwarder(0))
    }
}
