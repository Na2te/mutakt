package dev.mutakt.compiler

import org.jetbrains.org.objectweb.asm.ClassWriter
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

class FallbackInheritanceTest {
    @TempDir lateinit var dir: File

    private fun type(
        name: String, flags: Int = ACC_PUBLIC, parent: String = "java/lang/Object",
        interfaces: Array<String> = emptyArray(), body: ClassWriter.() -> Unit = {},
    ) = ClassWriter(ClassWriter.COMPUTE_MAXS).apply {
        visit(V17, flags, name, null, parent, interfaces)
        body()
        visitEnd()
    }.toByteArray()

    private fun ClassWriter.answer(value: Int, desc: String = "()I", name: String = "answer") {
        visitMethod(ACC_PUBLIC or ACC_SYNTHETIC, name, desc, null, null).apply {
            visitCode()
            visitLdcInsn(value)
            visitInsn(IRETURN)
            visitMaxs(0, 0)
            visitEnd()
        }
    }

    private fun check(originals: Map<String, ByteArray>, outputs: Map<String, ByteArray>, body: MethodNode.() -> Unit): String? {
        for ((name, bytes) in originals) File(dir, name).writeBytes(bytes)
        val method = MethodNode(ASM9, ACC_STATIC, "sample", "(LChild;)I", null, null).apply {
            body()
            visitInsn(IRETURN)
        }
        return generatedReferenceProblem("Caller", method, listOf(dir), outputs)
    }

    @Test
    fun inheritedCallsCheckTheDeclarationAndLookupPath() {
        fun parent(value: Int) = type("Parent") { answer(value) }
        fun child(parent: String = "Parent", body: ClassWriter.() -> Unit = {}) = type("Child", parent = parent) {
            answer(3, name = "read")
            answer(3, "(J)I")
            body()
        }
        val original = mapOf("Parent.class" to parent(1), "Child.class" to child())
        fun problem(changes: Map<String, ByteArray> = emptyMap()) = check(original, original + changes) {
            visitVarInsn(ALOAD, 0)
            visitMethodInsn(INVOKEVIRTUAL, "Child", "answer", "()I", false)
        }
        assertNull(problem())
        assertNull(problem(mapOf("Child.class" to child { answer(2, "(I)I") })))
        assertTrue("Parent.answer()I" in problem(mapOf("Parent.class" to parent(2))).orEmpty())
        for (replacement in listOf(child { answer(2) }, child("Other"))) {
            assertTrue("Child.answer()I" in problem(mapOf("Child.class" to replacement)).orEmpty())
        }
        // An override already present in the original cuts off the path to Parent.
        val local = original + ("Child.class" to child { answer(5) })
        assertNull(check(local, local + ("Parent.class" to parent(2))) {
            visitVarInsn(ALOAD, 0)
            visitMethodInsn(INVOKEVIRTUAL, "Child", "answer", "()I", false)
        })
    }

    @Test
    fun interfaceMethodsAndFieldsAreCheckedThroughTheReceiver() {
        fun contract(value: Int = 1, constant: Int = 7) = type("Contract", ACC_PUBLIC or ACC_INTERFACE or ACC_ABSTRACT) {
            answer(value)
            visitField(ACC_PUBLIC or ACC_FINAL or ACC_STATIC or ACC_SYNTHETIC, "KEY", "I", null, constant).visitEnd()
        }
        fun child(implemented: String = "Contract", body: ClassWriter.() -> Unit = {}) =
            type("Child", interfaces = arrayOf(implemented)) {
                visitField(ACC_PUBLIC, "other", "I", null, null).visitEnd()
                visitField(ACC_PUBLIC, "KEY", "F", null, null).visitEnd()
                body()
            }
        val original = mapOf("Contract.class" to contract(), "Child.class" to child())
        fun read(output: Map<String, ByteArray>) = check(original, output) {
            visitFieldInsn(GETSTATIC, "Child", "KEY", "I")
        }
        fun call(output: Map<String, ByteArray>) = check(original, output) {
            visitVarInsn(ALOAD, 0)
            visitMethodInsn(INVOKEVIRTUAL, "Child", "answer", "()I", false)
        }
        assertNull(call(original))
        assertNull(read(original))
        assertTrue("Contract.answer" in call(original + ("Contract.class" to contract(value = 2))).orEmpty())
        assertTrue("Contract.KEY" in read(original + ("Contract.class" to contract(constant = 8))).orEmpty())
        assertTrue("Child" in call(original + ("Child.class" to child("Other"))).orEmpty())
        assertTrue("Child" in read(original - "Child.class").orEmpty())
        val otherType = child { visitField(ACC_PUBLIC or ACC_STATIC, "KEY", "J", null, 9L).visitEnd() }
        assertNull(read(original + ("Child.class" to otherType)))
        val shadow = child { visitField(ACC_PUBLIC or ACC_STATIC, "KEY", "I", null, 9).visitEnd() }
        assertTrue("Child.KEY" in read(original + ("Child.class" to shadow)).orEmpty())
    }

    @Test
    fun anInheritedDollarNamedFieldIsCheckedEvenWithoutTheSyntheticFlag() {
        val name = "cache\$value"
        fun parent(value: Int) = type("Parent") {
            visitField(ACC_PUBLIC or ACC_STATIC or ACC_FINAL, "other", "I", null, 7).visitEnd()
            visitField(ACC_PUBLIC or ACC_STATIC or ACC_FINAL, name, "I", null, value).visitEnd()
        }
        val original = mapOf("Child.class" to type("Child", parent = "Parent"), "Parent.class" to parent(7))
        fun problem(value: Int) = check(original, original + ("Parent.class" to parent(value))) {
            visitFieldInsn(GETSTATIC, "Child", name, "I")
        }
        assertNull(problem(7))
        assertTrue("Parent.$name" in problem(8).orEmpty())
    }

    @Test
    fun arrayCloneRequiresItsGeneratedElementType() {
        val name = "Child\$WhenMappings"
        val owner = type(name)
        val original = mapOf("$name.class" to owner)
        fun problem(output: Map<String, ByteArray>) = check(original, output) {
            visitInsn(ACONST_NULL)
            visitMethodInsn(INVOKEVIRTUAL, "[L$name;", "clone", "()Ljava/lang/Object;", false)
            visitInsn(POP)
            visitInsn(ICONST_1)
        }
        assertNull(problem(original))
        assertTrue("class $name" in problem(emptyMap()).orEmpty())
    }

    @Test
    fun recursiveCallsAndCatchAllHandlersDoNotMaskMissingCatchTypes() {
        val caller = type("Caller") {
            visitMethod(ACC_STATIC or ACC_SYNTHETIC, "sample", "(LChild;)I", null, null).apply {
                visitCode()
                visitInsn(ICONST_0)
                visitInsn(IRETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
        }
        val local = type("Local", parent = "java/lang/Exception") {
            visitOuterClass("Caller", "sample", "(LChild;)I")
        }
        val original = mapOf("Local.class" to local, "Caller.class" to caller)
        fun problem(output: Map<String, ByteArray>) = check(original, output) {
            val start = Label()
            val end = Label()
            val handler = Label()
            visitTryCatchBlock(start, end, handler, "Local")
            visitTryCatchBlock(start, end, handler, null)
            visitLabel(start)
            visitVarInsn(ALOAD, 0)
            visitMethodInsn(INVOKESTATIC, "Caller", "sample", "(LChild;)I", false)
            visitLabel(end)
            visitInsn(IRETURN)
            visitLabel(handler)
            visitInsn(POP)
            visitInsn(ICONST_M1)
        }
        // Recursive calls target the method currently being restored.
        assertNull(problem(mapOf("Local.class" to local)))
        assertEquals("class Local, which is missing from the mutated output", problem(emptyMap()))
    }

    @Test
    fun aGeneratedClassAlsoRequiresItsGeneratedSupertypes() {
        val child = type("Child", ACC_PUBLIC or ACC_SYNTHETIC, "Base", arrayOf("Contract"))
        val base = type("Base", ACC_PUBLIC or ACC_SYNTHETIC) {
            answer(3)
            answer(4, "(I)I")
        }
        fun contract(value: Int) = type("Contract", ACC_PUBLIC or ACC_INTERFACE or ACC_ABSTRACT or ACC_SYNTHETIC) {
            answer(value)
        }
        val original = mapOf("Child.class" to child, "Base.class" to base, "Contract.class" to contract(1))
        fun problem(output: Map<String, ByteArray>) = check(original, output) {
            visitLdcInsn(Type.getObjectType("Child"))
            visitInsn(POP)
            visitInsn(ICONST_1)
        }
        assertNull(problem(original))
        assertEquals("class Base, which is missing from the mutated output", problem(original - "Base.class"))
        assertTrue("Contract" in problem(original + ("Contract.class" to contract(2))).orEmpty())
    }
}
