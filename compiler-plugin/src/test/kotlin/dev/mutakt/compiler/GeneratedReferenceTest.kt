package dev.mutakt.compiler

import org.jetbrains.org.objectweb.asm.ClassWriter
import org.jetbrains.org.objectweb.asm.ConstantDynamic
import org.jetbrains.org.objectweb.asm.Handle
import org.jetbrains.org.objectweb.asm.Label
import org.jetbrains.org.objectweb.asm.Opcodes.*
import org.jetbrains.org.objectweb.asm.Type
import org.jetbrains.org.objectweb.asm.tree.MethodNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class GeneratedReferenceTest {
    @TempDir lateinit var dir: File

    private val fieldAccess = ACC_PUBLIC or ACC_STATIC or ACC_FINAL

    private fun helper(
        access: Int = ACC_PUBLIC or ACC_SYNTHETIC,
        parent: String = "java/lang/Object",
        interfaces: Array<String> = emptyArray(),
        define: ClassWriter.() -> Unit = {},
    ) = ClassWriter(ClassWriter.COMPUTE_MAXS).apply {
        visit(V17, access, "Helper", null, parent, interfaces)
        define()
        visitEnd()
    }.toByteArray()

    private fun method(body: MethodNode.() -> Unit) =
        MethodNode(ASM9, ACC_STATIC, "sample", "()V", null, null).apply {
            body()
            visitInsn(RETURN)
        }

    private fun problem(before: ByteArray, after: ByteArray?, reference: MethodNode): String? {
        File(dir, "Helper.class").writeBytes(before)
        val output = if (after == null) emptyMap() else mapOf("Helper.class" to after)
        return generatedReferenceProblem("Caller", reference, listOf(dir), output)
    }

    private fun readText(bytes: ByteArray): Any? = object : ClassLoader() {
        fun load() = defineClass("Helper", bytes, 0, bytes.size)
    }.load().getField("text").get(null)

    private val readField = method {
        visitFieldInsn(GETSTATIC, "Helper", "text", "Ljava/lang/String;")
        visitInsn(POP)
    }

    @Test
    fun absentConstantAndTheStringNullAreDifferentGeneratedFieldValues() {
        fun constant(value: String?) = helper {
            visitField(fieldAccess, "text", "Ljava/lang/String;", null, value).visitEnd()
        }
        val original = constant(null)
        val changed = constant("null")
        assertNull(readText(original))
        assertEquals("null", readText(changed))
        assertNull(problem(original, original, readField))
        assertTrue(problem(original, changed, readField).orEmpty().contains("class Helper"))
    }

    @Test
    fun addingOrRemovingAStaticInitializerCanChangeASyntheticField() {
        fun owner(initialize: Boolean, text: String = "ready") = helper(ACC_PUBLIC) {
            visitField(fieldAccess or ACC_SYNTHETIC, "text", "Ljava/lang/String;", null, null).visitEnd()
            method {}.accept(this)
            if (initialize) {
                visitMethod(ACC_STATIC, "<clinit>", "()V", null, null).apply {
                    visitCode()
                    visitLdcInsn(text)
                    visitFieldInsn(PUTSTATIC, "Helper", "text", "Ljava/lang/String;")
                    visitInsn(RETURN)
                    visitMaxs(0, 0)
                    visitEnd()
                }
            }
        }
        val original = owner(false)
        val changed = owner(true)
        assertNull(readText(original))
        assertEquals("ready", readText(changed))
        assertNull(problem(original, original, readField))
        assertNull(problem(changed, changed, readField))
        assertTrue(problem(changed, owner(true, "later"), readField).orEmpty().contains("different code"))
        for ((before, after) in listOf(original to changed, changed to original)) {
            assertTrue(problem(before, after, readField).orEmpty().contains("initializer of field Helper.text"))
        }
    }

    @Test
    fun restoredCodeRequiresTheSameGeneratedClassShape() {
        val original = helper()
        val reference = method { visitLdcInsn(Type.getObjectType("Helper")); visitInsn(POP) }
        assertNull(problem(original, original, reference))
        for (changed in listOf(
            helper(ACC_PUBLIC), helper(parent = "java/lang/Exception"),
            helper(interfaces = arrayOf("java/io/Serializable")),
            helper { visitField(fieldAccess, "added", "I", null, 1).visitEnd() },
            helper { method {}.accept(this) },
        )) {
            assertEquals("class Helper, which is generated differently in the mutated output", problem(original, changed, reference))
        }
    }

    @Test
    fun dynamicConstantsAndArraysKeepTheirGeneratedDependencies() {
        val boot = Handle(H_INVOKESTATIC, "Bootstrap", "resolve",
            "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/Class;[Ljava/lang/Object;)Ljava/lang/Object;", false)
        fun constant(desc: String, vararg args: Any, bootstrap: Handle = boot) = method {
            visitLdcInsn(ConstantDynamic("value", desc, bootstrap, *args))
            visitInsn(POP)
        }
        val read = Handle(H_GETSTATIC, "Helper", "text", "Ljava/lang/String;", false)
        val original = helper { visitField(fieldAccess, "text", "Ljava/lang/String;", null, "saved").visitEnd() }
        for (ref in listOf(
            constant("LHelper;"),
            constant("Ljava/lang/Object;", read),
            constant("Ljava/lang/Object;", bootstrap = Handle(H_INVOKESTATIC, "Helper", "resolve", boot.desc, false)),
            constant("Ljava/lang/Object;", Type.getType("[LHelper;")),
            method {
                visitInsn(ICONST_1)
                visitInsn(ICONST_2)
                visitMultiANewArrayInsn("[[LHelper;", 2)
                visitInsn(POP)
            },
        )) {
            assertNull(problem(original, original, ref))
            assertEquals("class Helper, which is missing from the mutated output", problem(original, null, ref))
        }
        // A method handle targeting a field of an ordinary owner must still check the field.
        val owner = helper(ACC_PUBLIC) {
            visitField(fieldAccess or ACC_SYNTHETIC, "text", "Ljava/lang/String;", null, "saved").visitEnd()
        }
        val ref = constant("Ljava/lang/Object;", read)
        assertNull(problem(owner, owner, ref))
        assertTrue(problem(owner, helper(ACC_PUBLIC), ref).orEmpty().contains("field Helper.text"))
        assertTrue(problem(owner, null, ref).orEmpty().contains("class Helper"))
    }

    @Test
    fun dynamicCallsRequireBothTheResultTypeAndTheBootstrapMethod() {
        val signature = "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;"
        fun call(owner: String, result: String) = method {
            val bootstrap = Handle(H_INVOKESTATIC, owner, "link", signature, false)
            visitInvokeDynamicInsn("get", "()L$result;", bootstrap)
            visitInsn(POP)
        }

        // No bootstrap argument mentions Helper. Each call has exactly one dependency on it.
        val result = helper()
        val fromType = call("Bootstrap", "Helper")
        assertNull(problem(result, result, fromType))
        assertEquals("class Helper, which is missing from the mutated output", problem(result, null, fromType))

        val bootstrap = helper(ACC_PUBLIC) {
            visitMethod(ACC_PUBLIC or ACC_STATIC or ACC_SYNTHETIC, "link", signature, null, null).apply {
                visitCode()
                visitInsn(ACONST_NULL)
                visitInsn(ARETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
        }
        val fromBootstrap = call("Helper", "java/lang/Object")
        assertNull(problem(bootstrap, bootstrap, fromBootstrap))
        assertEquals("method Helper.link$signature, which is missing from the mutated class",
            problem(bootstrap, helper(ACC_PUBLIC), fromBootstrap))
    }

    @Test
    fun referencesThroughMemberTypesAndTypeChecksRequireTheirOwnClass() {
        val original = helper()
        val refs = listOf(
            method {
                visitMethodInsn(INVOKESTATIC, "Factory", "make", "()LHelper;", false)
                visitInsn(POP)
            },
            method {
                visitFieldInsn(GETSTATIC, "Factory", "cached", "LHelper;")
                visitInsn(POP)
            },
            method {
                visitInsn(ACONST_NULL)
                visitTypeInsn(INSTANCEOF, "Helper")
                visitInsn(POP)
            },
        )
        for (ref in refs) {
            assertNull(problem(original, original, ref))
            assertEquals("class Helper, which is missing from the mutated output", problem(original, null, ref))
        }
    }

    @Test
    fun aVirtualMethodHandleRequiresTheReferencedMethod() {
        val original = helper(ACC_PUBLIC) {
            visitMethod(ACC_PUBLIC or ACC_SYNTHETIC, "work", "()V", null, null).apply {
                visitCode()
                visitInsn(RETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
        }
        val reference = method {
            visitLdcInsn(Handle(H_INVOKEVIRTUAL, "Helper", "work", "()V", false))
            visitInsn(POP)
        }
        assertNull(problem(original, original, reference))
        assertTrue(problem(original, helper(ACC_PUBLIC), reference).orEmpty().contains("method Helper.work"))
    }

    @Test
    fun anOrdinaryStaticConstantIsIndependentOfUnrelatedInitialization() {
        val name = "a\$b"
        fun owner(value: Int, initial: Int) = helper(ACC_PUBLIC) {
            visitField(fieldAccess, name, "I", null, value).visitEnd()
            visitField(ACC_STATIC, "other", "I", null, null).visitEnd()
            visitMethod(ACC_STATIC, "<clinit>", "()V", null, null).apply {
                visitCode()
                visitLdcInsn(initial)
                visitFieldInsn(PUTSTATIC, "Helper", "other", "I")
                visitInsn(RETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
        }
        val reference = method {
            visitFieldInsn(GETSTATIC, "Helper", name, "I")
            visitInsn(POP)
        }
        val original = owner(1, 2)
        assertNull(problem(original, owner(1, 3), reference))
        assertTrue(problem(original, owner(4, 2), reference).orEmpty().contains("field Helper.$name"))
    }

    @Test
    fun aFoldableGateStillRequiresTheMethodCalledOnTheOriginalPath() {
        fun owner(gated: Boolean, nested: Boolean) = helper(ACC_PUBLIC) {
            visitMethod(ACC_STATIC or ACC_SYNTHETIC, "outer", "()V", null, null).apply {
                visitCode()
                if (gated) {
                    val originalPath = Label()
                    visitLdcInsn(":app")
                    visitInsn(ICONST_1)
                    visitMethodInsn(INVOKESTATIC, "dev/mutakt/runtime/MutantSwitch", GENERATED_GATE_NAME, "(Ljava/lang/String;I)Z", false)
                    visitJumpInsn(IFEQ, originalPath)
                    visitInsn(RETURN)
                    visitLabel(originalPath)
                }
                visitMethodInsn(INVOKESTATIC, "Helper", "inner", "()V", false)
                visitInsn(RETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
            if (nested) visitMethod(ACC_STATIC or ACC_SYNTHETIC, "inner", "()V", null, null).apply {
                visitCode()
                visitInsn(RETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
        }
        val call = method { visitMethodInsn(INVOKESTATIC, "Helper", "outer", "()V", false) }
        val original = owner(gated = false, nested = true)
        assertNull(problem(original, owner(gated = true, nested = true), call))
        assertTrue(problem(original, owner(gated = true, nested = false), call).orEmpty().contains("method Helper.inner"))
    }

    @Test
    fun comparingReferencedMethodsSupportsBranchesBeyondTheShortJumpLimit() {
        fun owner(value: Int) = helper(ACC_PUBLIC) {
            visitMethod(ACC_STATIC or ACC_SYNTHETIC, "wide", "(I)I", null, null).apply {
                visitCode()
                val done = Label()
                visitVarInsn(ILOAD, 0)
                visitJumpInsn(IFEQ, done)
                repeat(32_768) { visitInsn(NOP) }
                visitLabel(done)
                visitFrame(F_SAME, 0, null, 0, null)
                visitLdcInsn(value)
                visitInsn(IRETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
        }
        val call = method {
            visitInsn(ICONST_0)
            visitMethodInsn(INVOKESTATIC, "Helper", "wide", "(I)I", false)
            visitInsn(POP)
        }
        val original = owner(1)
        assertNull(problem(original, original, call))
        assertTrue(problem(original, owner(2), call).orEmpty().contains("different code"))
    }

    @Test
    fun onlyMatchingSyntheticFieldsMayBeReused() {
        val flags = fieldAccess or ACC_SYNTHETIC
        fun owner(access: Int = flags, text: String = "a", desc: String = "Ljava/lang/String;") = helper(ACC_PUBLIC) {
            visitField(access, "text", desc, null, if (desc == "I") 1 else text).visitEnd()
        }
        val original = owner()
        val renamed = helper(ACC_PUBLIC) { visitField(flags, "other", "Ljava/lang/String;", null, "a").visitEnd() }
        for (changed in listOf(renamed, owner(flags or ACC_TRANSIENT), owner(text = "b"), owner(desc = "I"))) {
            assertTrue(problem(original, changed, readField).orEmpty().contains("field Helper.text"))
        }
        val member = method {
            visitVarInsn(ALOAD, 0)
            visitFieldInsn(GETFIELD, "Helper", "name", "I")
            visitInsn(POP)
        }
        val instance = helper(ACC_PUBLIC) { visitField(ACC_SYNTHETIC, "name", "I", null, null).visitEnd() }
        assertNull(problem(instance, instance, member))
    }

    @Test
    fun aSyntheticMethodWithAnUnrecognizableGateCannotBeSubstituted() {
        fun owner(gated: Boolean, number: Int = ICONST_1) = helper(ACC_PUBLIC) {
            visitMethod(ACC_STATIC or ACC_SYNTHETIC, "delegate", "()V", null, null).apply {
                visitCode()
                if (gated) {
                    visitLdcInsn(":app")
                    visitInsn(number)
                    visitMethodInsn(INVOKESTATIC, "dev/mutakt/runtime/MutantSwitch", GENERATED_GATE_NAME, "(Ljava/lang/String;I)Z", false)
                    visitInsn(POP)
                }
                visitInsn(RETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
        }
        val call = method { visitMethodInsn(INVOKESTATIC, "Helper", "delegate", "()V", false) }
        val original = owner(false)
        val gated = owner(true)
        assertTrue(problem(original, null, call).orEmpty().contains("method Helper.delegate"))
        assertTrue(problem(original, helper(ACC_PUBLIC) { method {}.accept(this) }, call).orEmpty().contains("is missing"))
        assertTrue(problem(original, gated, call).orEmpty().contains("cannot be reduced"))
        assertTrue(problem(gated, original, call).orEmpty().contains("different code"))
        assertTrue(problem(gated, owner(true, ICONST_2), call).orEmpty().contains("different code"))
        assertNull(problem(gated, gated, call))
    }
}
