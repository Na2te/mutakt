package dev.mutakt.compiler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import javax.tools.ToolProvider

class CompilerRuntimeTest {
    @TempDir lateinit var dir: File

    private val stdlib = File(Unit::class.java.protectionDomain.codeSource.location.toURI())
    private val gate = "public static boolean isGeneratedMutantActive(String module, int id) { return false; }"
    private val selector = "public static <T> T selectSuspendResult(T a, boolean replace, T b) { return a; }"
    private val simple = "fun compute(n: Int) = n + 1"
    private val suspendFunction = "suspend fun compute(n: Int): Int = n"

    private fun runtime(methods: String, visibility: String = "public"): File {
        val folder = java.nio.file.Files.createTempDirectory(dir.toPath(), "runtime").toFile()
        val java = File(folder, "MutantSwitch.java").apply {
            writeText("package dev.mutakt.runtime; $visibility final class MutantSwitch { $methods }")
        }
        val javac = ToolProvider.getSystemJavaCompiler()
        assertEquals(0, javac.run(null, null, null, "-proc:none", "-d", folder.path, java.path))
        return folder
    }

    private fun rejected(source: String, name: String, vararg dependencies: File) {
        val catalog = File(dir, "failed.tsv")
        val failure = assertThrows(IllegalStateException::class.java) {
            compile(source, catalog, compilationClasspath = listOf(stdlib, *dependencies))
        }.message.orEmpty()
        assertTrue(failure.contains("mutakt-runtime") && failure.contains(name), failure.take(800))
        assertTrue(failure.contains("COMPILATION_ERROR"), failure.take(800))
        assertFalse(failure.contains("Exception"), failure.take(800))
        assertFalse(catalog.exists(), "a failed compile must not publish an incomplete catalog")
    }

    @Test fun aMissingRuntimeIsACompileError() {
        rejected(simple, GENERATED_GATE_NAME)
        rejected(simple, GENERATED_GATE_NAME, runtime(""))
        rejected(simple, GENERATED_GATE_NAME, runtime(gate, visibility = ""))
    }

    @Test fun theGateMustHaveTheExpectedJvmSignature() {
        for (wrong in listOf(
            gate.replace("static ", ""), gate.replace("int id", "long id"),
            gate.replace("String module", "Object module"), gate.replace("boolean", "Boolean"),
            gate.replace("public", "private"), gate.replace("public", "protected"), gate.replace(", int id", ""),
            gate.replace("static boolean", "static <T> boolean"),
        )) rejected(simple, GENERATED_GATE_NAME, runtime(wrong))
    }

    @Test fun suspendSelectorsAreRequiredOnlyByTheCorrespondingReturn() {
        val old = runtime(gate)
        assertEquals(6, compile(simple, compilationClasspath = listOf(stdlib, old)).call("compute", 5))
        rejected(suspendFunction, "selectSuspendResult", old)
        for (wrong in listOf(
            selector.replace("boolean", "int"), selector.replace("T a", "Object a").replace("return a", "return b"),
            selector.replace("T b", "Object b"), selector.replace("<T> T", "<T> Object"),
            selector.replace("<T>", "<T extends Number>"), selector.replace(", T b", ""),
            selector.replace("<T> ", "").replace("T ", "Object "),
        )) rejected(suspendFunction, "selectSuspendResult", runtime(gate + wrong))
        val inline = """
            @Suppress("mutakt") suspend inline fun now(n: Int): Int = n
            suspend fun compute(n: Int): Int = now(n)
        """.trimIndent()
        rejected(inline, "selectSuspendResultKeepingMarker", runtime(gate + selector))
        val wrongMarker = selector.replace("Result(", "ResultKeepingMarker(").replace("T b)", "T b, int marker)")
        rejected(inline, "selectSuspendResultKeepingMarker", runtime(gate + wrongMarker))
    }

    @Test fun unrelatedOverloadsDoNotHideCompatibleEntryPoints() {
        val methods = gate + gate.replace("int id", "long id") + selector + selector.replace("boolean", "int")
        val loader = compile("$simple\nsuspend fun read(n: Int): Int = n", compilationClasspath = listOf(stdlib, runtime(methods)))
        assertEquals(6, loader.call("compute", 5))
    }
}
