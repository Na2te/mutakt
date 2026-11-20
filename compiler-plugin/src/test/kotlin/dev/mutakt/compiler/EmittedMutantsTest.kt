package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.jetbrains.org.objectweb.asm.Opcodes
import org.jetbrains.org.objectweb.asm.tree.MethodNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URLClassLoader

class EmittedMutantsTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    @Test
    fun `generated gate operands are decoded exactly or rejected`() {
        val method = MethodNode(Opcodes.ASM9, Opcodes.ACC_STATIC, "sample", "()V", null, null)
        fun gate(name: String) {
            method.visitMethodInsn(Opcodes.INVOKESTATIC, "dev/mutakt/runtime/MutantSwitch", name, "(Ljava/lang/String;I)Z", false)
        }
        for (id in listOf(3, 120, 30_000, 80_000)) {
            method.visitLdcInsn(":test")
            when (id) {
                3 -> method.visitInsn(Opcodes.ICONST_3)
                120 -> method.visitIntInsn(Opcodes.BIPUSH, id)
                30_000 -> method.visitIntInsn(Opcodes.SIPUSH, id)
                else -> method.visitLdcInsn(id)
            }
            gate(GENERATED_GATE_NAME)
        }
        method.visitLdcInsn(":test")
        method.visitVarInsn(Opcodes.ILOAD, 0)
        gate("isMutantActive")
        assertEquals(setOf(":test#3", ":test#120", ":test#30000", ":test#80000"), mutantIds(method))
        method.visitLdcInsn(":test")
        method.visitVarInsn(Opcodes.ILOAD, 0)
        gate(GENERATED_GATE_NAME)
        assertThrows(IllegalStateException::class.java) { mutantIds(method) }
    }

    @Test
    fun `a foreign inline switch cannot keep an eliminated local ID alive`(@TempDir dir: File) {
        val library = compile("package lib\ninline fun added(x: Int) = (x + 2).toString()",
            File(dir, "library.tsv"), module = ":lib") as URLClassLoader
        val catalog = File(dir, "consumer.tsv")
        val source = """
            fun gone(x: Int): String { if (false) return (x + 1).toString(); return "" }
            fun fromLibrary(x: Int) = lib.added(x)
            fun local(x: Int) = (x + 3).toString()
        """.trimIndent()
        val loader = compile(source, catalog, module = ":app", additionalClasspath = library.urLs.map { File(it.toURI()) })
        assertEquals(listOf(":app#1"), MutantCatalog.read(catalog).map { it.id })
        activeMutant = ":lib#0"
        assertEquals("6", loader.call("fromLibrary", 8))
        assertEquals("11", loader.call("local", 8))
    }

    @Test
    fun `discarded inline arguments and unreachable statements have no published IDs`(@TempDir dir: File) {
        val source = """
            inline fun ignored(block: () -> Int) = "kept"
            fun erased(x: Int) = ignored { x + 1 }
            fun dead(x: Int): String { if (false) return (x + 1).toString(); return "kept" }
            fun live(x: Int) = (x + 1).toString()
            inline fun twice(block: () -> String) = block() + block()
            fun copied(x: Int) = twice { (x + 2).toString() }
            inline fun externalCaller(x: Int) = (x + 3).toString()
            fun publicProbe(key: String, index: Int): String =
                dev.mutakt.runtime.MutantSwitch.isMutantActive(key, index).toString()
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        for (threads in listOf(1, 2)) {
            val loader = compile(source, catalog, module = ":sample", arguments = listOf("-Xbackend-threads=$threads"))
            val live = MutantCatalog.read(catalog)
            assertEquals(listOf(4, 6, 7), live.map { it.line })
            assertEquals(listOf(":sample#2", ":sample#3", ":sample#4"), live.map { it.id })
            val eliminated = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }.filter { it[0] == "eliminated" }
            assertEquals(listOf(":sample#0", ":sample#1"), eliminated.map { it[3] })
            activeMutant = live[1].id
            assertEquals("66", loader.call("copied", 8))
            assertEquals("true", loader.call("publicProbe", ":sample", 3))
            activeMutant = NO_MUTANT
        }
    }
}
