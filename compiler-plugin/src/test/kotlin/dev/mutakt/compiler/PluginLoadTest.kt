package dev.mutakt.compiler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class PluginLoadTest {
    @Test
    fun `code compiled with the plugin keeps its behaviour`() {
        val loader = compile("fun add(a: Int, b: Int) = a + b")
        assertEquals(5, loader.call("add", 2, 3))
    }
}
