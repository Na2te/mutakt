package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.MessageCollectorAccess
import org.jetbrains.kotlin.config.messageCollector
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrBlock
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.isBoolean
import org.jetbrains.kotlin.ir.util.NaiveSourceBasedFileEntryImpl
import org.jetbrains.kotlin.ir.util.isNullConst
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid
import org.jetbrains.kotlin.ir.visitors.transformChildrenVoid
import org.jetbrains.kotlin.name.Name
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

/** Change only the IR signature. The original contract still refers to the source parameters. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
class LowerContractSignatures : TestFileRegistrar() {
    override fun change(file: IrFile) {
        val functions = file.declarations.filterIsInstance<IrSimpleFunction>().associateBy { it.name.asString() }
        for (name in listOf("text", "otherText")) {
            functions.getValue(name).parameters.single { it.kind == IrParameterKind.ExtensionReceiver }.kind = IrParameterKind.Regular
        }
        functions.getValue("match").typeParameters.single().name = Name.identifier("Element")
    }
}

/** Keep the JVM argument order, but expose context parameters as regular IR parameters. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
class LowerContextParameters : TestFileRegistrar() {
    override fun change(file: IrFile) {
        for (function in file.declarations.filterIsInstance<IrSimpleFunction>()) {
            if (function.name.asString() !in listOf("fromContext", "fromValue")) continue
            function.parameters.single { it.kind == IrParameterKind.Context }.kind = IrParameterKind.Regular
        }
    }
}

class HideContractMetadata : TestFileRegistrar() {
    override fun change(file: IrFile) {
        val guard = file.declarations.filterIsInstance<IrSimpleFunction>().single { it.name.asString() == "ensureText" }
        checkNotNull(guard.metadata)
        guard.metadata = null
    }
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

/** Simulate a preceding plugin folding null?.call() and null ?: fallback in place.
 * The outer block still carries K2's origin, but no longer ends in an IrWhen. */
class FoldNullChecks : TestFileRegistrar() {
    override fun change(file: IrFile) {
        val folder = Folder()
        file.acceptVoid(folder)
        check(folder.folded == 3)
    }

    private class Folder : IrVisitorVoid() {
        var folded = 0
        override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)
        override fun visitBlock(expression: IrBlock) {
            super.visitBlock(expression)
            if (expression.origin != IrStatementOrigin.ELVIS && expression.origin != IrStatementOrigin.SAFE_CALL) return
            val statements = expression.statements
            val input = (statements.first() as IrVariable).initializer!!
            val choice = statements.last() as IrWhen
            check(((input as? IrTypeOperatorCall)?.argument ?: input).isNullConst())
            statements[statements.lastIndex] = choice.branches.first().result
            // Retain the evaluation of an explicit cast on the left of Elvis.
            if (input.isNullConst() || expression.origin == IrStatementOrigin.SAFE_CALL) statements.removeAt(0)
            folded++
        }
    }
}

/** A later JVM optimization can erase a redundant store, so check before lowering. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
class CheckGuardStorage : TestFileRegistrar() {
    override fun change(file: IrFile) {
        val counts = file.declarations.filterIsInstance<IrSimpleFunction>().associate { function ->
            val counter = Counter()
            function.acceptVoid(counter)
            function.name.asString() to counter.stores
        }
        check(counts == mapOf("live" to 1, "dead" to 0, "suppressed" to 0, "narrow" to 0, "literal" to 0)) {
            "Unexpected mutable Boolean temporaries in enum guards: $counts"
        }
    }

    private class Counter : IrVisitorVoid() {
        var stores = 0

        override fun visitElement(element: IrElement) {
            if (element is IrVariable && element.origin == IrDeclarationOrigin.IR_TEMPORARY_VARIABLE &&
                element.isVar && element.type.isBoolean()) stores++
            element.acceptChildrenVoid(this)
        }
    }
}

internal fun testFilePlugin(dir: File, registrar: Class<out CompilerPluginRegistrar>): File {
    val jar = File(dir, registrar.simpleName + ".jar")
    JarOutputStream(jar.outputStream()).use { stream ->
        val types = listOf(registrar.superclass, registrar)
        for (type in types + types.flatMap { it.declaredClasses.toList() }) {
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

/** Exercise the public transformer with a caller-supplied list of call operators. */
abstract class SingleOperatorRegistrar(private val operator: MutationOperator) : CompilerPluginRegistrar() {
    override val pluginId = "mutakt.test.single-operator"
    override val supportsK2 = true

    override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) {
        IrGenerationExtension.registerExtension(Transform(configuration, operator))
    }

    private class Transform(
        private val configuration: CompilerConfiguration,
        private val operator: MutationOperator,
    ) : IrGenerationExtension {
        @OptIn(MessageCollectorAccess::class)
        override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
            val scope = ScopeRecord()
            val transformer = MutationTransformer(pluginContext, listOf(operator), messages = configuration.messageCollector, scope = scope)
            moduleFragment.transformChildrenVoid(transformer)
            check(transformer.mutants.map { it.operator } == listOf(operator.toString())) { transformer.mutants }
            check("NegateEquality" !in scope.render()) { scope.render() }
        }
    }
}

class ComparisonsOnly : SingleOperatorRegistrar(NegateComparison)

class CustomEqualityOnly : SingleOperatorRegistrar(Flip) {
    private data object Flip : MutationOperator by NegateEquality
}

class CompilerSourceInputsTest {
    @TempDir lateinit var dir: File
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    private fun plugin(registrar: Class<out TestFileRegistrar>) = testFilePlugin(dir, registrar)

    @Test
    fun foldedNullChecksKeepTheRemainingLogicalEdits() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            fun elvis(x: Any?, f: Boolean, b: Boolean) = if (f || (null ?: b)) enabled(x) else true
            fun retained(x: Any?, f: Boolean, b: Boolean) = if (f || ((null as Boolean?) ?: b)) enabled(x) else true
            fun safe(x: Any?, f: Boolean, b: Boolean) = if (f || (null as String?)?.isEmpty() == true) enabled(x) else true
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val original = compile(source, enabled = false)
        val edited = compile(source.replace("||", "&&"), enabled = false)
        val instrumented = compile(source, catalog, precedingPlugin = plugin(FoldNullChecks::class.java))
        val mutants = MutantCatalog.read(catalog)
        val comparison = mutants.single { it.operator == "NegateEquality" }
        assertEquals(4, comparison.line)
        activeMutant = comparison.id
        assertEquals(false, instrumented.call("safe", "x", false, false))
        val sites = mutants.filter { it.operator == "ReplaceLogical" }
        assertEquals(listOf(2, 3, 4), sites.map { it.line })
        for ((name, site) in listOf("elvis", "retained", "safe").zip(sites)) {
            for (f in listOf(false, true)) for (b in listOf(false, true)) {
                activeMutant = NO_MUTANT
                assertEquals(original.call(name, "x", f, b), instrumented.call(name, "x", f, b), name)
                activeMutant = site.id
                assertEquals(edited.call(name, "x", f, b), instrumented.call(name, "x", f, b), name)
            }
        }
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

    @Test
    fun comparisonOnlyTransformPreservesEqualityDispatchAndArithmetic() {
        val source = """
            enum class Mode { A, B }
            fun choose(x: Int): String {
                val name = when (x) { 1 -> "a"; 2 -> "b"; else -> "c" }
                val mode = if (x == 1) Mode.A else Mode.B
                val suffix = when (mode) { Mode.A -> "A"; Mode.B -> "B" }
                val other = when { x == 1 -> "!"; x == 2 -> "?"; else -> "." }
                return name + suffix + other + (if (x + 1 > 2) "yes" else "no")
            }
        """.trimIndent()
        val loader = compile(source, enabled = false, precedingPlugin = testFilePlugin(dir, ComparisonsOnly::class.java))
        val original = compile(source, enabled = false)
        val edited = compile(source.replace("> 2", "<= 2"), enabled = false)
        for (x in 0..3) {
            activeMutant = NO_MUTANT
            assertEquals(original.call("choose", x), loader.call("choose", x))
            activeMutant = "#0"
            assertEquals(edited.call("choose", x), loader.call("choose", x))
        }
    }

    @Test
    fun aCustomOperatorSeesTheWrittenGuardButNotGeneratedKeys() {
        val source = """
            enum class Pick { A, B }
            fun choose(index: Int): String = when (Pick.entries[index]) {
                Pick.A if index == 0 -> "first"
                Pick.B -> "second"
                else -> "unknown"
            }
        """.trimIndent()
        val plugin = testFilePlugin(dir, CustomEqualityOnly::class.java)
        val loader = compile(source, enabled = false, precedingPlugin = plugin)
        assertEquals("first", loader.call("choose", 0))
        assertEquals("second", loader.call("choose", 1))
        activeMutant = "#0"
        assertEquals("unknown", loader.call("choose", 0))
        assertEquals("second", loader.call("choose", 1))
    }

    @Test
    fun comparisonOnlyDispatchKeepsNullAndDynamicKeys() {
        val source = """
            enum class Mode { A, B }
            fun choose(key: Mode?, expected: Mode, x: Int): String {
                val a = when (key) { null if x == 1 -> 1; Mode.B -> 2; else -> 3 }
                val b = when (key) { expected -> 4; Mode.A -> 8; else -> 16 }
                val c = if (x == 1) 7 else if (x == 2) 8 else if (x == 3) 9 else 10
                return if (x > 0) (a + b + c).toString() else "0"
            }
            fun runTest(x: Int) = choose(null, Mode.B, x) + "/" + choose(Mode.B, Mode.B, x)
        """.trimIndent()
        val plugin = testFilePlugin(dir, ComparisonsOnly::class.java)
        val loader = compile(source, enabled = false, precedingPlugin = plugin)
        assertEquals("24/13", loader.call("runTest", 1))
        assertEquals("27/14", loader.call("runTest", 2))
        assertEquals("0/0", loader.call("runTest", 0))
        activeMutant = "#0"
        assertEquals("0/0", loader.call("runTest", 1))
        assertEquals("29/16", loader.call("runTest", 0))
    }

    @Test
    fun unselectedEqualityDoesNotCreateDispatchExclusions() {
        val source = """
            enum class Pick { A, B }
            @Suppress("mutakt") inline fun key(): Pick {
                val token = object { val value = Pick.B }
                return token.value
            }
            fun choose(index: Int): String {
                val value = when (val p = Pick.entries[index]) {
                    key() -> p == Pick.A
                    Pick.A -> p == Pick.A
                    else -> p == Pick.B
                }
                return if (index > 0) value.toString() else "first"
            }
        """.trimIndent()
        val plugin = testFilePlugin(dir, ComparisonsOnly::class.java)
        val loader = compile(source, enabled = false, precedingPlugin = plugin)
        assertEquals("first", loader.call("choose", 0))
        assertEquals("false", loader.call("choose", 1))
        activeMutant = "#0"
        assertEquals("true", loader.call("choose", 0))
        assertEquals("first", loader.call("choose", 1))
    }
}
