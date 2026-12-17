package dev.mutakt.compiler

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SmartCastLocalTypeTest {
    @Test
    fun onlyATypeInTheDeclarationPreventsInference() {
        val prefix = "val earlier: Any = 0\n"
        fun inferred(declaration: String): Boolean {
            val source = prefix + declaration
            return hasInferredLocalType(source, prefix.length, source.length)
        }
        assertTrue(inferred("val `key:alias` /* : Any */ = "))
        assertTrue(inferred("@get:Marker(value = 1) var key = "))
        assertFalse(inferred("@get:Marker(value = 1) val key: Any = "))
        assertFalse(inferred("var `a=b` /* = */ : Any? = "))
        assertTrue(inferred("val key = { s: String -> "))
    }

    @Test
    fun onlyUsableSourceRangesCanRuleOutInference() {
        val text = "val key: Any = "
        assertFalse(hasInferredLocalType(text, 0, text.length))
        assertTrue(hasInferredLocalType(null, 0, text.length))
        assertTrue(hasInferredLocalType(text, -1, text.length))
        assertTrue(hasInferredLocalType(text, 4, 0))
        assertTrue(hasInferredLocalType(text, 0, text.length + 1))
        assertTrue(hasInferredLocalType(text, 4, text.length))
        assertTrue(hasInferredLocalType(text, 0, 0))
    }
}
