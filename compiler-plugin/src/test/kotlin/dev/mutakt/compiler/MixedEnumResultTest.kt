package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * A `when` over an enum with a runtime key (`h.k`) and a comparison with the subject inside the branch result
 * (`if (s == E.A) ... else <leaf>`) must emit the leaf once. Copying it would define a second anonymous object, local
 * class or lambda class: a name that differs from the regular build, or a copy without gates that silently replaces
 * the instrumented class so that its sites are reported as eliminated.
 *
 * Every leaf here holds a conditional (`n > 0`) that is a mutation point inside the class or lambda.
 */
class MixedEnumResultTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    private val source = """
        enum class E { A, B, C }
        var n = 0
        class Holder { val k = E.B }
        fun pick(e: E) = e
        @Suppress("mutakt") fun describe(r: Any): String = if (r is Function0<*>) r.invoke().toString() else r.toString()
        fun obj(e: E, h: Holder): String {
            val r: Any = when (val s = pick(e)) {
                h.k -> if (s == E.A) "eqA" else object { override fun toString() = if (n > 0) "pos" else "nonpos" } // obj
                else -> "else"
            }
            return describe(r) + "|" + r.javaClass.name
        }
        fun local(e: E, h: Holder): String {
            val r: Any = when (val s = pick(e)) {
                h.k -> if (s == E.A) "eqA" else { class Local { override fun toString() = if (n < 0) "neg" else "nonneg" }; Local() } // local
                else -> "else"
            }
            return describe(r) + "|" + r.javaClass.name
        }
        fun lambda(e: E, h: Holder): String {
            val r: Any = when (val s = pick(e)) {
                h.k -> if (s == E.A) "eqA" else ({ if (n > 0) "pos" else "nonpos" }) // lambda
                else -> "else"
            }
            val second = { "second" }
            return describe(r) + "|" + describe(second) + "|" + r.javaClass.name
        }
        fun serializable(e: E, h: Holder): String {
            val r: Any = when (val s = pick(e)) {
                h.k -> if (s == E.A) "eqA" else (@JvmSerializableLambda { if (n > 0) "pos" else "nonpos" }) // serializable
                else -> "else"
            }
            return describe(r) + "|" + r.javaClass.name
        }
        fun nestedConditions(e: E, h: Holder, on: Boolean): String {
            val r: Any = when (val s = pick(e)) {
                h.k -> if (on) { if (s == E.A) "eqA" else object { override fun toString() = if (n > 0) "pos" else "nonpos" } } else "off" // nested
                else -> "else"
            }
            return describe(r) + "|" + r.javaClass.name
        }
    """.trimIndent()

    private val names = listOf("obj", "local", "lambda", "serializable", "nestedConditions")

    private fun run(loader: ClassLoader, name: String, e: Any, on: Boolean) = loader.loadClass("SourceKt").methods.single { it.name == name }.let { method ->
        val holder = loader.loadClass("Holder").getConstructor().newInstance()
        if (name == "nestedConditions") method.invoke(null, e, holder, on) else method.invoke(null, e, holder)
    } as String

    @Test
    fun `leaves with classes and lambdas are emitted once and keep their sites`(@TempDir dir: File) {
        for (lambdas in listOf("class", "indy")) {
            val flags = listOf("-Xlambdas=$lambdas", "-Xverify-ir=error")
            val catalog = File(dir, "$lambdas/mutants.tsv")
            val regular = compile(source, enabled = false, arguments = flags)
            val instrumented = compile(source, catalog, module = ":app", arguments = flags)
            val lines = source.lines()
            val sites = MutantCatalog.read(catalog)
            val eliminated = File(catalog.parentFile, SCOPE_FILE_NAME).readLines().drop(1).map { it.split('\t') }.filter { it[0] == "eliminated" }
            assertEquals(emptyList<List<String>>(), eliminated, "$lambdas: no site of a leaf may be reported eliminated")

            // An indy lambda has a generated name that changes from run to run, so only the value is compared for it.
            fun comparable(name: String, text: String) = if (lambdas == "indy" && name == "lambda") text.substringBeforeLast('|') else text
            val e = { l: ClassLoader -> l.loadClass("E").enumConstants.toList() }

            for (id in listOf(NO_MUTANT, ":other#1", ":app#99999")) {
                activeMutant = id
                for (name in names) for (i in 0..2) for (on in listOf(false, true)) {
                    assertEquals(
                        comparable(name, run(regular, name, e(regular)[i], on)),
                        comparable(name, run(instrumented, name, e(instrumented)[i], on)),
                        "$lambdas $name ${e(regular)[i]} on=$on id=$id",
                    )
                }
            }

            for (name in names) {
                val line = lines.indexOfFirst { it.endsWith("// ${if (name == "nestedConditions") "nested" else name}") } + 1
                val here = sites.filter { it.line == line }
                // The branch is on the leaf line: its key `h.k` comes first, then the subject comparison.
                val equalities = here.filter { it.operator == "NegateEquality" }.sortedBy { it.column }
                assertEquals(2, equalities.size, "$lambdas $name: $here")
                val comparison = equalities.last()
                val inside = here.filter { it.operator == "NegateComparison" || it.operator == "ConditionalBoundary" }
                assertEquals(2, inside.size, "$lambdas $name conditional sites in the leaf")
                assertTrue(comparison.column < inside.minOf { it.column }, "$name")
                assertTrue(here.all { it.id.startsWith(":app#") }, "$name ids are in the module's namespace: ${here.map { it.id }}")

                val original = run(regular, name, e(regular)[1], true)
                // A conditional inside the leaf flips its own result and nothing else.
                for (site in inside) {
                    activeMutant = site.id
                    val expected = if (name == "local") original.replace("nonneg", "neg") else original.replace("nonpos", "pos")
                    assertEquals(comparable(name, expected), comparable(name, run(instrumented, name, e(instrumented)[1], true)), "$lambdas $name ${site.operator}")
                    assertEquals(comparable(name, run(regular, name, e(regular)[0], true)),
                        comparable(name, run(instrumented, name, e(instrumented)[0], true)), "$lambdas $name ${site.operator} off the matched key")
                }
                // The comparison with the subject: `B` matches the key, so `s != E.A` takes the matching result.
                activeMutant = comparison.id
                val flipped = run(instrumented, name, e(instrumented)[1], true)
                assertTrue(flipped.startsWith("eqA|") && flipped.endsWith("|java.lang.String"), "$lambdas $name: $flipped")
                assertEquals(run(regular, name, e(regular)[0], true), run(instrumented, name, e(instrumented)[0], true), "$lambdas $name other key")
                activeMutant = NO_MUTANT
            }
        }
    }

    private val reshaped = """
        enum class E { A, B, C }
        var n = 0
        val trace = StringBuilder()
        @Suppress("mutakt") fun resetTrace() { trace.clear() }
        @Suppress("mutakt") fun getTraceText() = trace.toString()
        @Suppress("mutakt") fun probe(): Boolean { trace.append("p"); return true }
        class Holder { val k = E.B }
        fun pick(e: E) = e
        fun andShape(e: E, h: Holder): Boolean = when (val s = pick(e)) {
            h.k -> (s == E.A && probe()) // and
            else -> object { fun f() = n > 0 }.let { trace.append(it.javaClass.name); it.f() } // andSibling
        }
        fun nestedShape(e: E, h: Holder, on: Boolean): Boolean = when (val s = pick(e)) {
            h.k -> if (on) (s == E.A || probe()) else ({ n > 0 }).let { trace.append(it.javaClass.name); it() } // nested
            else -> (@JvmSerializableLambda { n > 0 }).let { trace.append(it.javaClass.name); it() } // nestedSibling
        }
    """.trimIndent()

    /**
     * Instrumentation rewrites `&&` and `||` in a result into other code. Branches next to that result must still be
     * emitted once: no site eliminated, no lambda or object class defined twice, and nothing differs from the regular build.
     */
    @Test
    fun `a rewritten logical operator in a result does not duplicate the sibling branches`(@TempDir dir: File) {
        val flags = listOf("-Xlambdas=class", "-Xverify-ir=error")
        val catalog = File(dir, "mutants.tsv")
        val regular = compile(reshaped, enabled = false, arguments = flags)
        val instrumented = compile(reshaped, catalog, module = ":app", arguments = flags)
        val sites = MutantCatalog.read(catalog)
        val eliminated = File(dir, SCOPE_FILE_NAME).readLines().drop(1).filter { it.startsWith("eliminated") }
        assertEquals(emptyList<String>(), eliminated)

        fun run(loader: ClassLoader, name: String, index: Int, on: Boolean): String {
            val e = loader.loadClass("E").enumConstants[index]
            val holder = loader.loadClass("Holder").getConstructor().newInstance()
            loader.call("resetTrace")
            val method = loader.loadClass("SourceKt").methods.single { it.name == name }
            val result = if (name == "nestedShape") method.invoke(null, e, holder, on) else method.invoke(null, e, holder)
            return "$result/${loader.call("getTraceText")}"
        }
        val cases = listOf("andShape", "nestedShape").flatMap { name -> (0..2).flatMap { i -> listOf(false, true).map { Triple(name, i, it) } } }
        for (id in listOf(NO_MUTANT, ":other#1", ":app#99999")) {
            activeMutant = id
            for ((name, i, on) in cases) {
                assertEquals(run(regular, name, i, on), run(instrumented, name, i, on), "$name $i $on id=$id")
            }
        }

        val lines = reshaped.lines()
        fun sitesOn(marker: String) = sites.filter { lines[it.line - 1].endsWith("// $marker") }
        // `n > 0` in the sibling branch is mutated even though the neighbour was rewritten: C does not match the key.
        for (marker in listOf("andSibling", "nestedSibling")) {
            val inside = sitesOn(marker).filter { it.operator == "NegateComparison" || it.operator == "ConditionalBoundary" }
            assertEquals(2, inside.size, marker)
            for (site in inside) {
                activeMutant = site.id
                val name = if (marker == "andSibling") "andShape" else "nestedShape"
                assertTrue(run(instrumented, name, 2, true).startsWith("true/"), "$marker ${site.operator}")
                assertTrue(run(regular, name, 2, true).startsWith("false/"), marker)
            }
        }
        // The rewritten operator itself: `s == E.A && probe()` with B becomes `||`, so probe runs and the result is true.
        val logical = sitesOn("and").single { it.operator == "ReplaceLogical" }
        activeMutant = logical.id
        assertEquals("true/p", run(instrumented, "andShape", 1, true))
        activeMutant = NO_MUTANT
        assertEquals("false/", run(instrumented, "andShape", 1, true))
    }

    private val declared = """
        enum class E { A, B, C }
        var n = 0
        val trace = StringBuilder()
        @Suppress("mutakt") fun resetTrace() { trace.clear() }
        @Suppress("mutakt") fun getTraceText() = trace.toString()
        @Suppress("mutakt", "UNCHECKED_CAST") fun <T> hole(): T = null as T
        @Suppress("mutakt") fun <T> via(f: () -> T): T { trace.append(f.javaClass.name).append(';'); return f() }
        class Holder { val k = E.B }
        fun pick(e: E) = e
        fun keyLambda(e: E, h: Holder): String = when (val s = pick(e)) {
            via { h.k } -> "matched" // keyKey
            else -> if (s == E.A) "eqA" else object { override fun toString() = if (n > 0) "pos" else "nonpos" }.toString() // keySibling
        }
        fun operandLambda(e: E, h: Holder): String = when (val s = pick(e)) {
            h.k -> if (s == E.A && via { n > 0 }) "yes" else "no" // operandKey
            else -> object { override fun toString() = if (n > 0) "pos" else "nonpos" }.toString() // operandSibling
        }
        fun forgedKey(h: Holder): String = when (val s = hole<E>()) {
            via { h.k } -> "matched" // forgedKey
            else -> if (s == E.A) "eqA" else "other"
        }
    """.trimIndent()

    /**
     * A lambda in a dispatch condition or in a Boolean result would be defined by both dispatch trees. Such a when keeps
     * its own dispatch: it publishes no mutant for its dispatch comparisons and says so in `dispatch_skipped` rows, while
     * the sibling branches and the lambda's own body are still mutated once. Off, foreign and unrelated ids match the
     * regular build, including closure names and a forged null's failure.
     */
    @Test
    fun `a declaration inside the dispatch keeps the ordinary when and records the skipped comparisons`(@TempDir dir: File) {
        val flags = listOf("-Xlambdas=class", "-Xverify-ir=error")
        val catalog = File(dir, "mutants.tsv")
        val regular = compile(declared, enabled = false, arguments = flags)
        val instrumented = compile(declared, catalog, module = ":app", arguments = flags)
        val sites = MutantCatalog.read(catalog)
        val scope = File(dir, SCOPE_FILE_NAME).readLines().drop(1).map { it.split('\t') }
        assertEquals(emptyList<List<String>>(), scope.filter { it[0] == "eliminated" })

        val lines = declared.lines()
        fun lineOf(marker: String) = lines.indexOfFirst { it.endsWith("// $marker") } + 1
        val skipped = scope.filter { it[0] == "dispatch_skipped" }
        for (marker in listOf("keyKey", "keySibling", "operandKey", "forgedKey")) {
            val rows = skipped.filter { it[2] == lineOf(marker).toString() }
            assertTrue(rows.isNotEmpty(), "$marker has skipped rows: $skipped")
            for (row in rows) {
                assertEquals("NegateEquality", row[3], marker)
                assertTrue(row[4].startsWith("column=") && row[4].endsWith("reason=declaration in dispatch"), row[4])
                // A skipped comparison has no mutant: nothing in the catalog sits at its position.
                val column = row[4].substringAfter("column=").substringBefore(';').toInt()
                assertTrue(sites.none { it.line == row[2].toInt() && it.column == column && it.operator == "NegateEquality" }, "$marker $row")
            }
        }

        fun run(loader: ClassLoader, name: String, index: Int): String {
            val holder = loader.loadClass("Holder").getConstructor().newInstance()
            loader.call("resetTrace")
            val method = loader.loadClass("SourceKt").methods.single { it.name == name }
            val result = try {
                if (name == "forgedKey") method.invoke(null, holder)
                else method.invoke(null, loader.loadClass("E").enumConstants[index], holder)
            } catch (ex: java.lang.reflect.InvocationTargetException) { ex.targetException.javaClass.name }
            return "$result/${loader.call("getTraceText")}"
        }
        val names = listOf("keyLambda", "operandLambda", "forgedKey")
        for (id in listOf(NO_MUTANT, ":other#1", ":app#99999") + sites.map { it.id }) {
            activeMutant = id
            for (name in names) for (i in 0..2) {
                val site = sites.firstOrNull { it.id == id }
                // Only the sibling's own `n > 0` may change anything; everything else behaves like the regular build.
                if (site != null && lines[site.line - 1].endsWith("// operandSibling") || site != null && lines[site.line - 1].endsWith("// keySibling")) continue
                if (site != null && name == "operandLambda" && lines[site.line - 1].endsWith("// operandKey")) continue
                assertEquals(run(regular, name, i), run(instrumented, name, i), "$name $i id=$id")
            }
        }

        // The sibling objects are mutated once: C reaches them, and `n > 0` negated reads "pos".
        for ((marker, name) in listOf("operandSibling" to "operandLambda", "keySibling" to "keyLambda")) {
            val inside = sites.filter { it.line == lineOf(marker) && (it.operator == "NegateComparison" || it.operator == "ConditionalBoundary") }
            assertEquals(2, inside.size, marker)
            for (site in inside) {
                activeMutant = site.id
                assertTrue(run(instrumented, name, 2).startsWith("pos/"), "$marker ${site.operator}: ${run(instrumented, name, 2)}")
            }
        }
        activeMutant = NO_MUTANT
    }

    private val switched = """
        enum class E { A, B, C }
        var n = 0
        val trace = StringBuilder()
        @Suppress("mutakt") fun resetTrace() { trace.clear() }
        @Suppress("mutakt") fun getTraceText() = trace.toString()
        @Suppress("mutakt", "UNCHECKED_CAST") fun <T> hole(): T = null as T
        @Suppress("mutakt") fun key(): Int { trace.append("key"); return 1 }
        class Holder { @JvmField val field = E.B }
        fun forged(h: Holder): Int {
            val x = n + 1
            return when (val s = hole<E>()) {
                h.field -> key()
                else -> when { x == 1 -> if (s == E.A) 10 else 11; x == 2 -> 3; x == 3 -> 4; else -> 5 } // forgedSwitch
            }
        }
        fun regular(e: E, h: Holder): Int {
            val x = n + 1
            return when (val s = e) {
                h.field -> key()
                else -> when { x == 1 -> if (s == E.A) 10 else 11; x == 2 -> 3; x == 3 -> 4; else -> 5 } // regularSwitch
            }
        }
    """.trimIndent()

    /**
     * A `when` in a result that the compiler turns into a switch is rewritten, and Kotlin would then not see its comparison
     * with the subject where the regular build does: the regular build fails on a forged null before the key runs, a build that
     * keeps the outer dispatch but rewrites the inner switch would not. The inner switch keeps its keys unmutated and records
     * them, the outer dispatch is still mutated, and every inactive id behaves like the regular build.
     */
    @Test
    fun `a switch inside a result is left as written so the forged null fails where the regular build fails`(@TempDir dir: File) {
        val flags = listOf("-Xlambdas=class", "-Xverify-ir=error")
        val catalog = File(dir, "mutants.tsv")
        val regular = compile(switched, enabled = false, arguments = flags)
        val instrumented = compile(switched, catalog, module = ":app", arguments = flags)
        val sites = MutantCatalog.read(catalog)
        val scope = File(dir, SCOPE_FILE_NAME).readLines().drop(1).map { it.split(Char(9)) }
        assertEquals(emptyList<List<String>>(), scope.filter { it[0] == "eliminated" })

        fun run(loader: ClassLoader, name: String, index: Int): String {
            val holder = loader.loadClass("Holder").getConstructor().newInstance()
            loader.call("resetTrace")
            val method = loader.loadClass("SourceKt").methods.single { it.name == name }
            val result = try {
                if (name == "forged") method.invoke(null, holder) else method.invoke(null, loader.loadClass("E").enumConstants[index], holder)
            } catch (ex: java.lang.reflect.InvocationTargetException) { ex.targetException.javaClass.name }
            return "$result/${loader.call("getTraceText")}"
        }
        // The regular build's behavior on the forged null is the thing to keep, so first make sure there is one to keep.
        assertEquals("java.lang.NullPointerException/", run(regular, "forged", 0))
        for (id in listOf(NO_MUTANT, ":other#1", ":app#99999")) {
            activeMutant = id
            for (name in listOf("forged", "regular")) for (i in 0..2) {
                assertEquals(run(regular, name, i), run(instrumented, name, i), "$name $i id=$id")
            }
        }

        val lines = switched.lines()
        for (marker in listOf("forgedSwitch", "regularSwitch")) {
            val line = lines.indexOfFirst { it.endsWith("// $marker") } + 1
            val rows = scope.filter { it[0] == "dispatch_skipped" && it[2] == line.toString() }
            assertEquals(3, rows.count { it[4].endsWith("reason=rewritten result") && it[3] == "NegateEquality" }, "$marker: $rows")
            for (row in rows) {
                val column = row[4].substringAfter("column=").substringBefore(';').toInt()
                assertTrue(sites.none { it.line == line && it.column == column && it.operator == "NegateEquality" }, "$marker $row")
            }
            // The comparison with the subject stays a mutation point: the outer dispatch is still mutated.
            assertEquals(1, sites.count { it.line == line && it.operator == "NegateEquality" }, "$marker $sites")
        }
        activeMutant = NO_MUTANT
    }
}
