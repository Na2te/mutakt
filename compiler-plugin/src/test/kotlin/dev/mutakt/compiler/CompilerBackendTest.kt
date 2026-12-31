package dev.mutakt.compiler

import org.jetbrains.kotlin.backend.jvm.JvmLoweredDeclarationOrigin
import org.jetbrains.kotlin.ir.builders.declarations.buildFun
import org.jetbrains.kotlin.ir.declarations.impl.IrFactoryImpl
import org.jetbrains.kotlin.name.Name
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CompilerBackendTest {
    @Test
    fun `only the inline copy of a suspend function skips optional optimizations`() {
        val entry = IrFactoryImpl.buildFun { name = Name.identifier("big") }
        val copy = IrFactoryImpl.buildFun {
            name = Name.identifier("big\$\$forInline")
            origin = JvmLoweredDeclarationOrigin.FOR_INLINE_STATE_MACHINE_TEMPLATE
        }
        // Kotlin 2.4 uses the declaration origin. Kotlin 2.5 uses the emitted method name.
        assertFalse(mandatoryOptimizationsOnly(entry, entry.name.asString()))
        assertTrue(mandatoryOptimizationsOnly(copy, copy.name.asString()))
    }
}
