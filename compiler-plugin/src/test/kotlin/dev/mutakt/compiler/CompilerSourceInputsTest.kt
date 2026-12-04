package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.util.NaiveSourceBasedFileEntryImpl
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URLClassLoader
import java.net.URLEncoder
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

@OptIn(ExperimentalCompilerApi::class)
abstract class TestFileRegistrar : CompilerPluginRegistrar(), IrGenerationExtension {
    final override val pluginId = "mutakt.test.file-entry"
    final override val supportsK2 = true

    final override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) {
        IrGenerationExtension.registerExtension(this@TestFileRegistrar)
    }

    final override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        change(moduleFragment.files.single())
    }

    abstract fun change(file: IrFile)
}

class FileWithoutMetadata : TestFileRegistrar() {
    override fun change(file: IrFile) {
        checkNotNull(file.metadata)
        file.metadata = null
    }
}

class FileWithTabInPath : TestFileRegistrar() {
    override fun change(file: IrFile) {
        val entry = file.fileEntry
        val source = File(entry.name)
        val name = File(File(source.parentFile, "test\tdirectory"), source.name).path
        file.fileEntry = NaiveSourceBasedFileEntryImpl(name, entry.lineStartOffsets, entry.maxOffset, entry.firstRelevantLineIndex)
    }
}

class CompilerSourceInputsTest {
    @TempDir lateinit var dir: File
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    private fun plugin(registrar: Class<out TestFileRegistrar>): File {
        val jar = File(dir, registrar.simpleName + ".jar")
        JarOutputStream(jar.outputStream()).use { stream ->
            for (type in listOf(TestFileRegistrar::class.java, registrar)) {
                val entry = type.name.replace('.', '/') + ".class"
                stream.putNextEntry(JarEntry(entry))
                checkNotNull(type.classLoader.getResourceAsStream(entry)).use { it.copyTo(stream) }
                stream.closeEntry()
            }
            stream.putNextEntry(JarEntry("META-INF/services/org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar"))
            stream.write((registrar.name + "\n").toByteArray())
            stream.closeEntry()
        }
        return jar
    }

    @Test
    fun firstTypeFactPreservesOverloadResolution() {
        assertOverloadChoice("Any", "pick(x)", "pick(x as Any?)")
    }

    @Test
    fun inferredLocalPreservesOverloadWithoutFileMetadata() {
        assertOverloadChoice(
            "Any?",
            "val key = x ?: \"\"; pick(key)",
            "val key = x ?: \"\"; pick(key as Any?)",
            plugin(FileWithoutMetadata::class.java),
        )
    }

    private fun assertOverloadChoice(type: String, narrowed: String, widened: String, preceding: File? = null) {
        val source = """
            @Suppress("mutakt", "UNUSED_PARAMETER") fun pick(x: Any?): Int = 7
            @Suppress("mutakt", "UNUSED_PARAMETER") fun pick(x: String): Int = 11
            fun narrowed(x: $type, flag: Boolean): Int = if (flag || x is String) { $narrowed } else 17
            fun widened(x: $type, flag: Boolean): Int = if (flag || x is String) { $widened } else 17
        """.trimIndent()
        val original = compile(source, enabled = false)
        val hand = compile(source.replace("||", "&&"), enabled = false)
        val catalog = File(dir, "mutants.tsv")
        val instrumented = compile(source, catalog = catalog, precedingPlugin = preceding)
        assertEquals(7, original.call("narrowed", "x", true))
        assertEquals(7, instrumented.call("narrowed", "x", true))
        assertEquals(11, hand.call("narrowed", "x", true))
        val skipped = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }
            .filter { it[0] == "smart_cast_skipped" && it[3] == "ReplaceLogical" }
        assertEquals(listOf("3"), skipped.map { it[2] })
        val kept = MutantCatalog.read(catalog).filter { it.operator == "ReplaceLogical" }
        assertEquals(listOf(4), kept.map { it.line })
        activeMutant = kept.single().id
        for (x in listOf("x", 3)) for (flag in listOf(true, false)) {
            assertEquals(hand.call("widened", x, flag), instrumented.call("widened", x, flag))
        }
    }

    @Test
    fun tabInGeneratedPathRequiresADiagnosticOnlyWhenWritingACatalog() {
        val source = "fun addOne(value: Int): Int = value + 1"
        val registrar = plugin(FileWithTabInPath::class.java)
        val catalog = File(dir, "mutants.tsv")
        val original = (compile(source, enabled = false) as URLClassLoader).use { File(it.urLs.single().toURI()) }
        val options = listOf("-P", "plugin:$PLUGIN_ID:original-classes=" + URLEncoder.encode(original.path, Charsets.UTF_8))
        val error = assertThrows(IllegalStateException::class.java) {
            compile(source, catalog = catalog, arguments = options, precedingPlugin = registrar)
        }
        assertTrue(error.message.orEmpty().contains("the mutant catalog cannot store source paths"))
        assertTrue(error.message.orEmpty().contains("test\\tdirectory"))
        assertFalse(catalog.exists())
        assertFalse(File(dir, SCOPE_FILE_NAME).exists())
        assertFalse(File(dir, "scope.sha256").exists())
        val withoutCatalog = compile(source, arguments = options, precedingPlugin = registrar)
        assertEquals(5, withoutCatalog.call("addOne", 4))
    }
}
