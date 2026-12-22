package dev.mutakt.compiler

import org.jetbrains.kotlin.backend.jvm.extensions.ClassGenerator
import org.jetbrains.kotlin.backend.jvm.extensions.ClassGeneratorExtension
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.MessageCollectorAccess
import org.jetbrains.kotlin.config.messageCollector
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.org.objectweb.asm.Opcodes.*
import org.jetbrains.org.objectweb.asm.tree.InsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** Exercise the optimizer with the actual backend state, without modifying the class being compiled. */
class OptimizerProbe : CompilerPluginRegistrar() {
    override val pluginId = "mutakt.test.optimizer"
    override val supportsK2 = true

    override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) {
        ClassGeneratorExtension.registerExtension(Probe(configuration))
    }

    private class Probe(private val config: CompilerConfiguration) : ClassGeneratorExtension {
        @OptIn(MessageCollectorAccess::class)
        override fun generateClass(generator: ClassGenerator, declaration: IrClass?): ClassGenerator {
            val optimizer = checkNotNull(EmittedCode.below(generator))
            // A compiler may rename a field or the JVM may deny reflective access.
            check(EmittedCode.below(generator) { _, name -> throw NoSuchFieldException(name) } == null)
            check(EmittedCode.below(generator) { _, name -> throw SecurityException(name) } == null)
            check(EmittedCode.below(generator) { _, _ -> null } == null)

            fun sample() = MethodNode(ASM9, ACC_STATIC, "sample", "()V", null, null).apply {
                visitCode()
                visitInsn(RETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
            val broken = sample()
            // POP on an empty stack fails analysis. It must not be accepted as a size proof.
            broken.instructions.insert(InsnNode(POP))
            check(!optimizer.fits(broken, null))
            check(broken.instructions.map { it.opcode } == listOf(POP, RETURN))
            val valid = sample().apply { exceptions = null }
            check(optimizer.fits(valid, null))
            check(fitsJvmCodeLimit(valid))
            config.messageCollector.report(CompilerMessageSeverity.FIXED_WARNING, "optimizer probe completed")
            return generator
        }
    }
}

class OptimizerProbeTest {
    @Test
    fun unknownBackendsAndFailedOptimizationDoNotProveAMethodFits(@TempDir dir: File) {
        val log = StringBuilder()
        val compiled = compile("fun sample() = 7", enabled = false, output = log,
            precedingPlugin = testFilePlugin(dir, OptimizerProbe::class.java))
        assertTrue("optimizer probe completed" in log, log.toString())
        assertEquals(7, compiled.call("sample"))
    }
}
