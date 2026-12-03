package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URLClassLoader
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

class SmartCastControlFlowTest {
    @TempDir lateinit var dir: File
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    private fun skipped(operator: String): List<Pair<Int, Int>> =
        File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }
            .filter { it[0] == "smart_cast_skipped" && it[3] == operator }
            .map { row ->
                val column = row[4].split(';').single { it.startsWith("column=") }
                row[2].toInt() to column.substringAfter('=').toInt()
            }.sortedBy { it.first }

    private fun String.position(lineText: String, token: String): Pair<Int, Int> {
        val (line, text) = lines().withIndex().single { lineText in it.value }
        val column = text.indexOf(token)
        require(column >= 0) { text }
        return line + 1 to column + 1
    }

    @Test
    fun theFiveIndependentSitesRemainAndAllThreeSmartCastSitesAreAccountedFor() {
        val source = """
            import java.util.Objects
            import kotlin.contracts.*
            fun accepted(code: String?): Boolean =
                code != null && code.hashCode() != 0
            @OptIn(ExperimentalContracts::class)
            fun checkFallback(code: String?) {
                contract { returns() implies (code != null) }
                requireNotNull(code) { "missing code" }
            }
            fun fallbackHash(code: String?): Int =
                try {
                    checkFallback(code)
                    code.hashCode()
                } catch (_: IllegalArgumentException) {
                    0
                }
            @OptIn(ExperimentalContracts::class)
            fun checkRejection(code: String?) {
                contract { returns() implies (code != null) }
                Objects.requireNonNull(code, "explicit input validation")
            }
            fun requiredHash(code: String?): Int {
                checkRejection(code)
                return code.hashCode()
            }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val instrumented = compile(source, catalog)
        val plain = compile(source, enabled = false)
        val edits = compile(source.replace("&&", "||")
            .replace("checkFallback(code)", "Unit").replace("checkRejection(code)", "Unit"), enabled = false)
        fun probe(loader: ClassLoader) = listOf(
            loader.outcome("accepted", null), loader.outcome("accepted", ""),
            loader.outcome("fallbackHash", null), loader.outcome("requiredHash", null),
        )
        assertEquals(listOf(false, false, 0, Thrown(NullPointerException::class.java, "explicit input validation")), probe(plain))
        assertEquals(probe(plain), probe(instrumented))
        assertEquals(listOf(false, true, 0, 0), probe(edits))

        val logical = source.position("&&", "&&")
        val fallback = source.position("checkFallback(code)", "checkFallback")
        val rejection = source.position("checkRejection(code)", "checkRejection")
        val expected = listOf(
            "NegateEquality" to logical.first, "TrueReturn" to logical.first, "FalseReturn" to logical.first,
            "ZeroReturn" to source.position("try {", "try").first,
            "ZeroReturn" to source.position("return code.hashCode()", "return").first,
        )
        val actual = MutantCatalog.read(catalog).map { it.operator to it.line }
        assertEquals(expected.size, actual.size)
        assertEquals(expected.toSet(), actual.toSet())
        assertEquals(listOf(logical), skipped("ReplaceLogical"))
        assertEquals(listOf(fallback, rejection), skipped("RemoveUnitCall"))
    }

    @Test
    fun logicalEditsCheckNarrowingInOperandsAndInTheFollowingBranches() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            class Box(val key: Any?)
            fun narrowed(x: Any?) = x is String && enabled(x)
            fun inverse(x: Any?) = x !is String || enabled(x)
            fun inBranch(x: Any?, flag: Boolean): Boolean { if (x is String && flag) return enabled(x); return false }
            fun fromRight(x: Any?, flag: Boolean) = if (flag && x is String) enabled(x) else false
            fun afterExit(x: Any?, flag: Boolean): Boolean { if (x !is String || flag) return false; return enabled(x) }
            fun inLoop(x: Any?, flag: Boolean): Boolean { while (x is String && flag) return enabled(x); return false }
            fun property(b: Box) = b.key is String && enabled(b.key)
            fun whenGuard(x: Any?, flag: Boolean) = when (flag) { true if x is String && enabled(x) -> true; else -> false }
            fun stable(x: Any?) = x is String && enabled(x as Any?)
            fun independent(x: Any?, flag: Boolean): Boolean { if (x !is String) return false; return flag && enabled(x) }
            @Suppress("mutakt") fun predicate(x: Any?) = x == null
            fun checkedAgain(x: Any?): Boolean { if (!predicate(x) && x !is String) return false; if (x is String) return enabled(x); return false }
            fun onlyNonNull(x: Any?): Boolean { if (x != null) return x is String && enabled(x); return false }
            fun reassigned(x: Any?, replacement: Any?): Boolean { var key = x; if (key is String) { key = replacement; return key is String && enabled(key) }; return false }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val instrumented = compile(source, catalog)
        val original = compile(source, enabled = false)
        val manual = compile(source.replace("&&", "||"), enabled = false)
        assertEquals(false, manual.call("narrowed", null))
        fun stableResults(loader: ClassLoader) = listOf(null, "x", 42).map { loader.outcome("stable", it) }
        assertEquals(listOf(false, false, false), stableResults(original))
        assertEquals(stableResults(original), stableResults(instrumented))
        assertEquals(listOf(false, true, false), stableResults(manual))
        assertEquals(false, manual.outcome("onlyNonNull", 42))
        assertEquals(false, manual.outcome("reassigned", "x", 42))
        val mutants = MutantCatalog.read(catalog).filter { it.operator == "ReplaceLogical" }
        val stable = source.position("fun stable", "&&")
        val independent = source.position("fun independent", "&&")
        val checkedAgain = source.position("fun checkedAgain", "&&")
        assertEquals(listOf(stable, independent, checkedAgain), mutants.map { it.line to it.column })
        activeMutant = mutants.single { it.line == stable.first }.id
        assertEquals(stableResults(manual), stableResults(instrumented))
        activeMutant = mutants.single { it.line == independent.first }.id
        assertEquals(true, manual.call("independent", "x", false))
        assertEquals(manual.call("independent", "x", false), instrumented.call("independent", "x", false))
        activeMutant = mutants.single { it.line == checkedAgain.first }.id
        assertEquals(true, original.call("checkedAgain", "x"))
        assertEquals(false, manual.call("checkedAgain", "x"))
        assertEquals(manual.call("checkedAgain", "x"), instrumented.call("checkedAgain", "x"))
        val affected = listOf(
            "narrowed" to "&&", "inverse" to "||", "inBranch" to "&&", "fromRight" to "&&", "afterExit" to "||",
            "inLoop" to "&&", "property" to "&&", "whenGuard" to "&&",
            "onlyNonNull" to "&&", "reassigned" to "&&",
        )
        assertEquals(affected.map { (name, op) -> source.position("fun " + name, op) }, skipped("ReplaceLogical"))
    }

    @Test
    fun externalContractsOnArgumentsAndReceiversAreRecognizedWithoutExcludingUnrelatedCalls() {
        val library = """
            package guards
            import kotlin.contracts.*
            @OptIn(ExperimentalContracts::class)
            fun requireText(value: Any?) { contract { returns() implies (value is String) }; require(value is String) }
            @OptIn(ExperimentalContracts::class)
            fun String?.requirePresent() { contract { returns() implies (this@requirePresent != null) }; requireNotNull(this) }
            fun observe(value: Any?) {}
        """.trimIndent()
        val jar = File(dir, "guards.jar")
        (compile(library, enabled = false) as URLClassLoader).use { loader ->
            val classes = File(loader.urLs.single().toURI())
            JarOutputStream(jar.outputStream()).use { output ->
                for (file in classes.walkTopDown().filter(File::isFile)) {
                    output.putNextEntry(JarEntry(file.relativeTo(classes).invariantSeparatorsPath))
                    file.inputStream().use { it.copyTo(output) }
                    output.closeEntry()
                }
            }
        }
        val source = """
            import guards.*
            import dev.mutakt.compiler.JavaStrings.enabled
            import dev.mutakt.compiler.JavaStrings
            fun record(key: Any?) {}
            fun argument(key: Any?): Boolean { requireText(key); return enabled(key) }
            fun receiver(key: String?): Int { key.requirePresent(); return key.hashCode() }
            fun unrelated(key: Any?, other: Any?): Boolean { observe(key); return other is String && enabled(other) }
            fun sameLocal(key: Any?): Boolean { record(key); return key is String && enabled(key) }
            fun sameExternal(key: Any?): Boolean { observe(key); return key is String && enabled(key) }
            fun sameJava(key: Any?): Boolean { JavaStrings.observe(key); return key is String && enabled(key) }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        compile(source, catalog, additionalClasspath = listOf(jar))
        val calls = MutantCatalog.read(catalog).filter { it.operator == "RemoveUnitCall" }
        val ordinary = listOf("unrelated" to "observe", "sameLocal" to "record", "sameExternal" to "observe", "sameJava" to "observe")
        assertEquals(ordinary.map { (name, call) -> source.position("fun " + name, call) }, calls.map { it.line to it.column })
        assertEquals(
            listOf(source.position("fun argument", "requireText"), source.position("fun receiver", "requirePresent")),
            skipped("RemoveUnitCall"),
        )
    }
}
