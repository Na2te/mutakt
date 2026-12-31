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

    @Test
    fun readAndWriteRegionsIncludeBothEndpoints() {
        val bounds = listOf(Int.MIN_VALUE, -1, 0, 1, 2, 3, 4, Int.MAX_VALUE)
        val positions = listOf(intArrayOf(), intArrayOf(1), intArrayOf(0, 2, 2, 4), intArrayOf(Int.MIN_VALUE, Int.MAX_VALUE))
        for (values in positions) for (start in bounds) for (end in bounds) {
            val region = start..end
            assertEquals(values.any { it in region }, values.hasPositionIn(region), "${values.contentToString()} in $region")
        }
    }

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
    fun reassignmentsAndDisjointTypeChecksKeepTheOriginalOverload() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            fun local(a: Any, b: Any, flag: Boolean): Boolean {
                var x: Any = a
                val match = flag || x is String
                x = b
                return if (match) enabled(x) else true
            }
            class Holder(var value: Any)
            fun property(a: Any, b: Any, flag: Boolean): Boolean {
                val holder = Holder(a)
                val previous = flag || holder.value is String
                holder.value = b
                return if (previous) enabled(holder.value) else true
            }
            fun either(x: Any, y: Any, flag: Boolean) =
                if (flag || (x is String || y is String)) enabled(x) || enabled(y) else true
        """.trimIndent()
        val original = compile(source, enabled = false)
        val edited = compile(source.replace("flag ||", "flag &&"), enabled = false)
        val catalog = File(dir, "sites.tsv")
        val instrumented = compile(source, catalog)
        val sites = MutantCatalog.read(catalog).filter { it.operator == "ReplaceLogical" }
        for ((name, marker) in listOf("local" to "val match", "property" to "val previous", "either" to "if (flag")) {
            val position = source.position(marker, "||")
            val site = sites.single { (it.line to it.column) == position }
            assertEquals(false, original.call(name, "a", "b", false), name)
            assertEquals(true, edited.call(name, "a", "b", false), name)
            for (x in listOf(7, "a")) for (y in listOf(9, "b")) for (flag in listOf(false, true)) {
                activeMutant = NO_MUTANT
                assertEquals(original.call(name, x, y, flag), instrumented.call(name, x, y, flag), name)
                activeMutant = site.id
                assertEquals(edited.call(name, x, y, flag), instrumented.call(name, x, y, flag), name)
            }
        }
    }

    @Test
    fun aDiscardedResultStillEstablishesItsNormalReturnContract() {
        val source = """
            @file:OptIn(kotlin.contracts.ExperimentalContracts::class)
            import dev.mutakt.compiler.JavaStrings.enabled
            import kotlin.contracts.*
            fun guard(ok: Boolean): Boolean {
                contract { returns() implies ok }
                require(ok)
                return ok
            }
            fun use(x: Any, take: Boolean, flag: Boolean): Boolean {
                if (take) guard(flag || x is String) else return false
                return enabled(x)
            }
        """.trimIndent()
        val edited = compile(source.replace("||", "&&"), enabled = false)
        val catalog = File(dir, "sites.tsv")
        val instrumented = compile(source, catalog)
        assertEquals(false, compile(source, enabled = false).call("use", "x", true, true))
        assertEquals(false, instrumented.call("use", "x", true, true))
        assertEquals(true, edited.call("use", "x", true, true))
        assertEquals(emptyList<Mutant>(), MutantCatalog.read(catalog).filter { it.operator == "ReplaceLogical" })
        assertEquals(listOf(source.position("if (take)", "||")), skipped("ReplaceLogical"))
    }

    @Test
    fun logicalEditsPreserveOverloadResolutionAfterAWhenExit() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            fun first(x: Any?, flag: Boolean, stop: Boolean): Boolean { when { flag && x !is String -> return false; else -> Unit }; return enabled(x) }
            fun implicit(x: Any?, flag: Boolean, stop: Boolean): Boolean { when { flag && x !is String -> return false }; return enabled(x) }
            fun several(x: Any?, flag: Boolean, stop: Boolean): Boolean { when { flag && x !is String -> return false; stop -> return false; else -> Unit }; return enabled(x) }
            fun later(x: Any?, flag: Boolean, stop: Boolean): Boolean { when { stop -> return false; flag && x !is String -> return false; else -> Unit }; return enabled(x) }
            fun onMatch(x: Any?, flag: Boolean, stop: Boolean): Boolean { when { stop -> return false; flag || x is String -> Unit; else -> return false }; return enabled(x) }
            fun alternative(x: Any?, flag: Boolean, stop: Boolean): Boolean { when { stop -> Unit; flag && x !is String -> return false; else -> Unit }; return enabled(x) }
            fun widened(x: Any?, flag: Boolean, stop: Boolean): Boolean { when { flag && x !is String -> return false; else -> Unit }; return enabled(x as Any?) }
        """.trimIndent()
        val changed = source.lines().joinToString("\n") { line ->
            if ("fun onMatch(" in line) line.replace("||", "&&") else line.replace("&&", "||")
        }
        val original = compile(source, enabled = false)
        val hand = compile(changed, enabled = false)
        val file = File(dir, "sites.tsv")
        val instrumented = compile(source, file)
        val affected = listOf("first", "implicit", "several", "later", "onMatch")
        val stable = listOf("alternative", "widened")
        fun position(name: String) = source.position("fun $name(", if (name == "onMatch") "||" else "&&")
        val logical = MutantCatalog.read(file).filter { it.operator == "ReplaceLogical" }.associateBy { it.line to it.column }
        for (name in affected) {
            val flag = name == "onMatch"
            assertEquals(false, original.call(name, "x", flag, false), name)
            assertEquals(false, instrumented.call(name, "x", flag, false), name)
            assertEquals(true, hand.call(name, "x", flag, false), name)
        }
        assertEquals(affected.map(::position), skipped("ReplaceLogical"))
        assertEquals(stable.map(::position).toSet(), logical.keys)
        for (name in stable) for (x in listOf(null, 27, "x")) for (flag in listOf(false, true)) for (stop in listOf(false, true)) {
            activeMutant = NO_MUTANT
            assertEquals(original.call(name, x, flag, stop), instrumented.call(name, x, flag, stop), name)
            activeMutant = logical.getValue(position(name)).id
            assertEquals(hand.call(name, x, flag, stop), instrumented.call(name, x, flag, stop), name)
        }
    }

    @Test
    fun logicalEditsPreserveOverloadResolutionAfterNestedChoices() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            fun subject(x: Any?, flag: Boolean, take: Boolean): Boolean { when (flag && x !is String) { true -> return false; false -> Unit }; return enabled(x) }
            fun named(x: Any?, flag: Boolean, take: Boolean): Boolean { when (val matched = flag && x !is String) { true -> return false; false -> Unit }; return enabled(x) }
            fun nested(x: Any?, flag: Boolean, take: Boolean): Boolean { if (take) { when { flag && x !is String -> return false; else -> Unit } } else { if (x !is String) return false }; return enabled(x) }
            fun nestedWhen(x: Any?, flag: Boolean, take: Boolean): Boolean { when { take -> { if (flag && x !is String) return false }; else -> { if (x !is String) return false } }; return enabled(x) }
            fun withTail(x: Any?, flag: Boolean, take: Boolean): Boolean { if (take) { if (flag && x !is String) return false; touch() } else { if (x !is String) return false }; return enabled(x) }
            fun checkedAgain(x: Any?, flag: Boolean, take: Boolean): Boolean { var v = x; if (take) { if (v !is String) return false; v = opaque(x); if (flag && v !is String) return false } else { if (v !is String) return false }; return enabled(v) }
            fun open(x: Any?, flag: Boolean, take: Boolean): Boolean { if (take) { if (flag && x !is String) return false } else Unit; return enabled(x) }
            fun widened(x: Any?, flag: Boolean, take: Boolean): Boolean { when (flag && x !is String) { true -> return false; false -> Unit }; return enabled(x as Any?) }
            fun reassigned(x: Any?, flag: Boolean, take: Boolean): Boolean { var v = x; if (take) { if (flag && v !is String) return false; v = opaque(x) } else { if (v !is String) return false }; return enabled(v) }
            @Suppress("mutakt") fun touch() = Unit
            @Suppress("mutakt") fun opaque(x: Any?): Any? = x
        """.trimIndent()
        checkCompoundSelections(
            source, affected = listOf("subject", "named", "nested", "nestedWhen", "withTail", "checkedAgain"),
            stable = listOf("open", "widened", "reassigned"),
            distinguishingInput = "x", otherInputs = listOf(null, 7), originalResult = false, narrowedResult = true,
            operator = "&&", distinguishingFlag = false,
        )
    }

    @Test
    fun logicalEditsPreserveOverloadResolutionForCompoundElvisOperands() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            fun branch(x: Any?, flag: Boolean, useX: Boolean) = if (flag || x is String) enabled((if (useX) x else null) ?: "") else false
            fun caught(x: Any?, flag: Boolean, useX: Boolean) = if (flag || x is String) enabled((try { if (useX) x else null } catch (_: Exception) { "" }) ?: "") else false
            fun inferred(x: Any?, flag: Boolean, useX: Boolean): Boolean { if (flag || x is String) { val part = if (useX) x else null; return enabled(part ?: "") }; return false }
            fun typed(x: Any?, flag: Boolean, useX: Boolean): Boolean { if (flag || x is String) { val part: Any? = if (useX) x else null; return enabled(part ?: "") }; return false }
            fun widened(x: Any?, flag: Boolean, useX: Boolean) = if (flag || x is String) enabled(((if (useX) x else null) ?: "") as Any) else false
        """.trimIndent()
        checkCompoundSelections(
            source, affected = listOf("branch", "caught", "inferred"), stable = listOf("typed", "widened"),
            distinguishingInput = "x", otherInputs = listOf(null, 7), originalResult = false, narrowedResult = true,
        )
    }

    @Test
    fun logicalEditsPreserveTheTypeOfCompoundSafeCallReceiversAndWhenSubjects() {
        val source = """
            import dev.mutakt.compiler.JavaFieldFixture as Box
            fun safe(x: Box?, flag: Boolean, take: Boolean) = if (flag || x is Box.Child) (if (take) x else null)?.number ?: -1 else -1
            fun inferred(x: Box?, flag: Boolean, take: Boolean): Int { if (flag || x is Box.Child) { val receiver = if (take) x else null; return receiver?.number ?: -1 }; return -1 }
            fun subject(x: Box?, flag: Boolean, take: Boolean) = if (flag || x is Box.Child) when (val key = if (take) x else null) { null -> -1; else -> key.number } else -1
            fun typed(x: Box?, flag: Boolean, take: Boolean): Int { if (flag || x is Box.Child) { val receiver: Box? = if (take) x else null; return receiver?.number ?: -1 }; return -1 }
            fun written(x: Box?, flag: Boolean, take: Boolean) = if (flag || x is Box.Child) when (val key: Box? = if (take) x else null) { null -> -1; else -> key.number } else -1
            fun before(x: Box?, flag: Boolean, take: Boolean): Int { val key = if (take) x else null; return if (flag || x is Box.Child) key?.number ?: -1 else -1 }
            fun directSubtype(x: Box?, flag: Boolean, take: Boolean) = if (flag || x is Box.Child) x?.number ?: -1 else -1
            fun declaredAlias(x: Box?, flag: Boolean, take: Boolean): Int { if (flag || x is Box.Child) { val first = x; val next = first; return next?.number ?: -1 }; return -1 }
            fun directNonNull(x: Box?, flag: Boolean, take: Boolean) = if (flag || x != null) x?.number ?: -1 else -1
        """.trimIndent()
        checkCompoundSelections(
            source, affected = listOf("safe", "inferred", "subject", "directSubtype", "declaredAlias"),
            stable = listOf("typed", "written", "before", "directNonNull"),
            distinguishingInput = JavaFieldFixture.Child(), otherInputs = listOf(null, JavaFieldFixture(3)),
            originalResult = 7, narrowedResult = 11,
        )
    }

    @Test
    fun nonNullResultsCanNarrowTheReceiverOrSafeCastInput() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.checked
            import dev.mutakt.compiler.JavaStrings.enabled
            fun cast(x: Any?, f: Boolean, b: Boolean) = if (f || (x as? String) != null) enabled(x) else b
            fun alias(x: Any?, f: Boolean, b: Boolean): Boolean { val a = x as? String; val y = a; return if (f || null != y) enabled(x) else b }
            fun member(x: Any?, f: Boolean, b: Boolean) = if (f || (x as? String)?.length != null) enabled(x) else b
            fun instance(x: Any?, f: Boolean, b: Boolean) = if (f || (x as? String) is CharSequence) enabled(x) else b
            fun compared(x: Any?, f: Boolean, b: Boolean) = if (f || (x as? String) == "x") enabled(x) else b
            fun nested(x: String?, f: Boolean, b: Boolean) = if (f || 1 == x?.trim()?.length) checked(x) else b
            fun floating(x: String?, f: Boolean, b: Boolean) = if (f || x?.length?.toDouble() == 1.0) checked(x) else b
            fun property(x: String?, f: Boolean, b: Boolean): Boolean { val len: Int? = x?.length; return if (f || len != null) checked(x) else b }
            fun equal(x: String?, f: Boolean, b: Boolean) = if (f || x == "x".trim()) checked(x) else b
            fun upcast(x: String?, f: Boolean, b: Boolean) = if (f || (x as Any?) != null) checked(x) else b
            fun boolean(x: String?, f: Boolean, b: Boolean) = if (f || x?.isNotEmpty() == true) checked(x) else b
            fun reversed(x: String?, f: Boolean, b: Boolean) = if (f || false == x?.isEmpty()) checked(x) else b
            fun fallback(x: Any?, f: Boolean, b: Boolean) = if (f || ((x as? String)?.isNotEmpty() ?: false)) enabled(x) else b
            fun inverted(x: String?, f: Boolean, b: Boolean) = if (f || !(x?.isEmpty() ?: true)) checked(x) else b
            fun mismatch(x: String?, f: Boolean, b: Boolean) = if (f || x?.length != 2) checked(x) else b
            fun nullable(x: String?, f: Boolean, b: Boolean) = if (f || x == ("x" as String?)) checked(x) else b
            fun explicit(x: String?, f: Boolean, b: Boolean) = if (f || (x as Any?) != null) checked(x as Any?) else b
            fun other(x: String?, f: Boolean, b: Boolean) = if (f || x?.isEmpty() != true) checked(x) else b
            fun unknown(x: String?, f: Boolean, b: Boolean) = if (f || (x?.isNotEmpty() ?: b)) checked(x) else b
            fun choice(x: Any?, f: Boolean, b: Boolean) = if (f || when (x as? String) { "skip" -> false; else -> true }) enabled(x) else b
            fun reassigned(x: Any?, f: Boolean, b: Boolean): Boolean { var y = x as? String; y = if (b) "" else null; return if (f || y != null) enabled(x) else b }
            fun widened(x: Any?, f: Boolean, b: Boolean) = if (f || (x as? String) != null) enabled(x as Any?) else b
        """.trimIndent()
        checkCompoundSelections(
            source, affected = listOf("cast", "alias", "member", "instance", "compared", "nested", "floating", "property",
                "equal", "upcast", "boolean", "reversed", "fallback", "inverted"),
            stable = listOf("mismatch", "nullable", "explicit", "other", "unknown", "choice", "reassigned", "widened"),
            distinguishingInput = "x", otherInputs = listOf(null, "", "yz"), originalResult = false, narrowedResult = true,
        )
    }

    @Test
    fun elvisExitsProveTheLeftOperandWasPresentButDoNotForwardItsBooleanContract() {
        val source = """
            @file:OptIn(kotlin.contracts.ExperimentalContracts::class)
            import kotlin.contracts.*
            import dev.mutakt.compiler.JavaStrings.checked
            import dev.mutakt.compiler.JavaStrings.enabled
            fun find(x: Any?): String? {
                contract { returnsNotNull() implies (x is String) }
                return x as? String
            }
            fun detect(x: Any?): Boolean? {
                contract { returns(true) implies (x is String) }
                return if (x == null) null else x is String
            }
            fun text(s: String) = s.isNotEmpty()
            fun early(x: String?, f: Boolean, b: Boolean): Boolean { return if (f || (x ?: return false).isNotEmpty()) checked(x) else b }
            fun cast(x: Any?, f: Boolean, b: Boolean): Boolean { return if (f || text((x as? String) ?: return false)) enabled(x) else b }
            fun receiver(x: Any?, f: Boolean, b: Boolean): Boolean { return if (f || ((x as? String)?.isNotEmpty() ?: return b)) enabled(x) else b }
            fun length(x: Any?, f: Boolean, b: Boolean): Boolean { return if (f || (find(x)?.length ?: return b) > 0) enabled(x) else b }
            fun throws(x: Any?, f: Boolean, b: Boolean) = if (f || (find(x) ?: error("absent")).isNotEmpty()) enabled(x) else b
            fun constant(x: Any?, f: Boolean, b: Boolean) = if (f || (find(x)?.isNotEmpty() ?: false)) enabled(x) else b
            fun nullable(x: Any?, f: Boolean, b: Boolean) = if (f || (detect(x) ?: false)) enabled(x) else b
            fun nullableExit(x: Any?, f: Boolean, b: Boolean): Boolean { return if (f || (detect(x) ?: return b)) enabled(x) else b }
            fun fallback(x: Any?, f: Boolean, b: Boolean) = if (f || (find(x) ?: "other").isNotEmpty()) enabled(x) else b
            fun unknown(x: Any?, f: Boolean, b: Boolean) = if (f || (find(x)?.isNotEmpty() ?: b)) enabled(x) else b
            fun choice(x: Any?, f: Boolean, b: Boolean) = if (f || when (b) { true -> true; else -> x is String }) enabled(x) else b
            fun widened(x: Any?, f: Boolean, b: Boolean): Boolean { return if (f || (find(x) ?: return b).isNotEmpty()) enabled(x as Any?) else b }
        """.trimIndent()
        checkCompoundSelections(
            source, affected = listOf("early", "cast", "receiver", "length", "throws", "constant"),
            stable = listOf("nullable", "nullableExit", "fallback", "unknown", "choice", "widened"),
            distinguishingInput = "x", otherInputs = listOf(null, ""), originalResult = false, narrowedResult = true,
        )
    }

    @Test
    fun observedContractResultsSurviveAliasesAndSafeCalls() {
        val source = """
            @file:OptIn(kotlin.contracts.ExperimentalContracts::class)
            import kotlin.contracts.*
            import dev.mutakt.compiler.JavaStrings.enabled
            fun detect(x: Any?): Boolean? {
                contract { returns(true) implies (x is String) }
                return if (x == null) null else x is String
            }
            fun find(x: Any?): String? {
                contract { returnsNotNull() implies (x is String) }
                return x as? String
            }
            fun absent(x: Any?): CharSequence? {
                contract { returns(null) implies (x is String) }
                return if (x is String) null else "other"
            }
            fun missing(x: Any?): Boolean { contract { returns(true) implies (x == null) }; return x == null }
            fun negate(b: Boolean): Boolean { contract { returns(true) implies !b }; return !b }
            fun alias(x: Any?, f: Boolean, b: Boolean): Boolean { val y = detect(x); return if (f || y == true) enabled(x) else b }
            fun force(x: Any?, f: Boolean, b: Boolean) = if (f || detect(x)!!) enabled(x) else b
            fun member(x: Any?, f: Boolean, b: Boolean) = if (f || find(x)?.length == 1) enabled(x) else b
            fun safeNot(x: Any?, f: Boolean, b: Boolean) = if (f || detect(x)?.not() == false) enabled(x) else b
            fun wrapped(x: Any?, f: Boolean, b: Boolean): Boolean { val y = detect(x)?.not(); return if (f || y == false) enabled(x) else b }
            fun nonNull(x: Any?, f: Boolean, b: Boolean): Boolean { val y = find(x); return if (f || y != null) enabled(x) else b }
            fun nullAlias(x: Any?, f: Boolean, b: Boolean): Boolean { val y = absent(x); val z = y; return if (f || z == null) enabled(x) else b }
            fun predicate(x: Any?, f: Boolean, b: Boolean) = if (f || missing(absent(x))) enabled(x) else b
            fun inverse(x: Any?, f: Boolean, b: Boolean) = if (f || negate(x !is String)) enabled(x) else b
            fun nullSelector(x: Any?, f: Boolean, b: Boolean) = if (f || absent(x)?.length == null) enabled(x) else b
            fun failedCast(x: Any?, f: Boolean, b: Boolean) = if (f || (absent(x) as? String) == null) enabled(x) else b
            fun castResult(x: Any?, f: Boolean, b: Boolean) = if (f || (detect(x) as? Boolean) == true) enabled(x) else b
            fun mismatch(x: Any?, f: Boolean, b: Boolean): Boolean { val y = detect(x); return if (f || y != false) enabled(x) else b }
            fun changed(x: Any?, f: Boolean, b: Boolean): Boolean { var a = x; val y = find(a); a = 7; return if (f || y != null) enabled(a) else b }
            fun widened(x: Any?, f: Boolean, b: Boolean) = if (f || detect(x)!!) enabled(x as Any?) else b
        """.trimIndent()
        checkCompoundSelections(
            source, affected = listOf("alias", "force", "member", "safeNot", "wrapped", "nonNull", "nullAlias", "predicate", "inverse"),
            stable = listOf("nullSelector", "failedCast", "castResult", "mismatch", "changed", "widened"),
            distinguishingInput = "x", otherInputs = listOf(null, 7, ""), originalResult = false, narrowedResult = true,
        )
    }

    @Test
    fun aSafeCallCanProveASelectorContractOnlyWhenItRan() {
        val source = """
            @file:OptIn(kotlin.contracts.ExperimentalContracts::class)
            import kotlin.contracts.*
            import dev.mutakt.compiler.JavaStrings.enabled
            fun maybe(b: Boolean): String? = if (b) "yes" else null
            fun String.find(x: Any?): String? {
                contract { returnsNotNull() implies (x is String) }
                return x as? String
            }
            fun String.absent(x: Any?): String? {
                contract { returns(null) implies (x is String) }
                return if (x is String) null else "other"
            }
            fun String.prove(x: Any?): Boolean {
                contract { returns() implies (x is String) }
                require(x is String)
                return true
            }
            fun String.detect(x: Any?): Boolean {
                contract { returns(true) implies (x is String) }
                return x is String
            }
            fun found(x: Any?, f: Boolean, b: Boolean) = if (f || maybe(b)?.find(x) != null) enabled(x) else b
            fun nested(x: Any?, f: Boolean, b: Boolean) = if (f || maybe(b)?.find(x)?.length == 1) enabled(x) else b
            fun alias(x: Any?, f: Boolean, b: Boolean): Boolean { val y = maybe(b)?.find(x); return if (f || y != null) enabled(x) else b }
            fun matching(x: Any?, f: Boolean, b: Boolean) = if (f || maybe(b)?.detect(x) == true) enabled(x) else b
            fun forced(x: Any?, f: Boolean, b: Boolean) = if (f || maybe(b)?.detect(x)!!) enabled(x) else b
            fun narrowed(x: Any?, f: Boolean, b: Boolean): Boolean { val y = maybe(b)?.detect(x); if (y !is Boolean) return b; return if (f || y) enabled(x) else b }
            fun required(x: Any?, f: Boolean, b: Boolean) = if (f || (maybe(b)?.prove(x) ?: false)) enabled(x) else b
            fun widened(x: Any?, f: Boolean, b: Boolean): Boolean { val y: Any? = maybe(b)?.detect(x); return if (f || y == true) enabled(x) else b }
            fun maySkip(x: Any?, f: Boolean, b: Boolean) = if (f || (maybe(b)?.prove(x) ?: true)) enabled(x) else b
            fun eitherNull(x: Any?, f: Boolean, b: Boolean) = if (f || maybe(b)?.absent(x) == null) enabled(x) else b
            fun elvis(x: Any?, f: Boolean, b: Boolean) = if (f || (maybe(b)?.detect(x) ?: false)) enabled(x) else b
        """.trimIndent()
        checkCompoundSelections(
            source, affected = listOf("found", "nested", "alias", "matching", "forced", "narrowed", "required"),
            stable = listOf("widened", "maySkip", "eitherNull", "elvis"),
            distinguishingInput = "x", otherInputs = listOf(null, "", 7), originalResult = false, narrowedResult = true,
        )
    }

    @Test
    fun aSingleAssignmentCanBindAValToAValueOrPredicate() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            fun predicate(x: Any?, f: Boolean, b: Boolean): Boolean { val y: Boolean; y = x is String; return if (f || y) enabled(x) else b }
            fun conditional(x: Any?, f: Boolean, b: Boolean): Boolean { val y: Boolean; if (b) y = x is String else return b; return if (f || y) enabled(x) else b }
            fun nullable(x: Any?, f: Boolean, b: Boolean): Boolean { val y: Boolean? = x is String; return if (f || y == true) enabled(x) else b }
            fun cast(x: Any?, f: Boolean, b: Boolean): Boolean { val y: String?; y = x as? String; return if (f || y?.isNotEmpty() == true) enabled(x) else b }
            fun checkAlias(x: Any?, f: Boolean, b: Boolean): Boolean { val y: Any?; y = x; return if (f || y is String) enabled(x) else b }
            fun useAlias(x: Any?, f: Boolean, b: Boolean): Boolean { val y: Any?; y = x; return if (f || x is String) enabled(y) else b }
            fun mutable(x: Any?, f: Boolean, b: Boolean): Boolean { var y: Boolean; y = x is String; return if (f || y) enabled(x) else b }
            fun either(x: Any?, f: Boolean, b: Boolean): Boolean { val y: Boolean; if (b) y = x is String else y = b; return if (f || y) enabled(x) else b }
            fun different(x: Any?, f: Boolean, b: Boolean): Boolean { val y: Any?; if (b) y = x else y = 7; return if (f || y is String) enabled(x) else b }
        """.trimIndent()
        checkCompoundSelections(
            source, affected = listOf("predicate", "conditional", "nullable", "cast", "checkAlias", "useAlias"),
            stable = listOf("mutable", "either", "different"),
            distinguishingInput = "x", otherInputs = listOf(null, 7, ""), originalResult = false, narrowedResult = true,
        )
    }

    @Test
    fun removingAGuardCanInvalidateASmartCastOnADelayedAlias() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            import dev.mutakt.compiler.JavaStrings.checked
            fun useAlias(x: Any?, f: Boolean, b: Boolean): Boolean { val y: Any?; y = x; return if (f && x is String) enabled(y) else b }
            fun chain(x: Any?, f: Boolean, b: Boolean): Boolean { val y: Any?; y = x; val z = y; return if (f && x is String) enabled(z) else b }
            fun nonNull(x: String?, f: Boolean, b: Boolean): Boolean { val y: String?; y = x; return if (f && x != null) checked(y) else b }
            fun widened(x: Any?, f: Boolean, b: Boolean): Boolean { val y: Any?; y = x; return if (f && x is String) !enabled(y as Any?) else b }
        """.trimIndent()
        checkCompoundSelections(
            source, affected = listOf("useAlias", "chain", "nonNull"), stable = listOf("widened"),
            distinguishingInput = "x", otherInputs = listOf(null, ""), originalResult = true, narrowedResult = false,
            operator = "&&",
        )
    }

    @Test
    fun theOuterRightOperandUsesFactsFromTheEditedInnerCondition() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            fun both(x: Any?, f: Boolean) = (f || x is String) && enabled(x)
            fun either(x: Any?, f: Boolean) = (f && x !is String) || enabled(x)
        """.trimIndent()
        val catalog = File(dir, "sites.tsv")
        val plain = compile(source, enabled = false)
        val inner = compile(source.replace("f || x is", "f && x is").replace("f && x !is", "f || x !is"), enabled = false)
        val outer = compile(source.replace("x is String) &&", "x is String) ||")
            .replace("x !is String) ||", "x !is String) &&"), enabled = false)
        val measured = compile(source, catalog)
        val sites = MutantCatalog.read(catalog).filter { it.operator == "ReplaceLogical" }.associateBy { it.line to it.column }
        assertEquals(listOf(source.position("fun both", "||"), source.position("fun either", "&&")), skipped("ReplaceLogical"))
        assertEquals(setOf(source.position("fun both", "&&"), source.position("fun either", "||")), sites.keys)
        for ((name, op) in listOf("both" to "&&", "either" to "||")) {
            val flag = name == "both"
            assertEquals(false, plain.call(name, "x", flag), name)
            assertEquals(true, inner.call(name, "x", flag), name)
            val site = sites.getValue(source.position("fun $name", op))
            for (x in listOf(null, 7, "x")) for (f in listOf(false, true)) {
                activeMutant = NO_MUTANT
                assertEquals(plain.call(name, x, f), measured.call(name, x, f), name)
                activeMutant = site.id
                assertEquals(outer.call(name, x, f), measured.call(name, x, f), name)
            }
        }
    }

    @Test
    fun aNewFactCanChangeOneArgumentWhileTheOtherFactsStayTheSame() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            fun both(x: Any?, y: Any?, f: Boolean): Boolean {
                enabled(y)
                return if (y is String && (f || x is String)) enabled(x) else false
            }
        """.trimIndent()
        val catalog = File(dir, "sites.tsv")
        val original = compile(source, enabled = false)
        val inner = compile(source.replace("||", "&&"), enabled = false)
        val outer = compile(source.replace("&&", "||"), enabled = false)
        val instrumented = compile(source, catalog)
        assertEquals(false, original.call("both", "x", "y", true))
        assertEquals(true, inner.call("both", "x", "y", true))
        assertEquals(listOf(source.position("return if", "||")), skipped("ReplaceLogical"))
        val site = MutantCatalog.read(catalog).single { it.operator == "ReplaceLogical" }
        assertEquals(source.position("return if", "&&"), site.line to site.column)
        for (x in listOf("x", 7, null)) for (y in listOf("y", null)) for (flag in listOf(true, false)) {
            activeMutant = NO_MUTANT
            assertEquals(original.call("both", x, y, flag), instrumented.call("both", x, y, flag))
            activeMutant = site.id
            assertEquals(outer.call("both", x, y, flag), instrumented.call("both", x, y, flag))
        }
    }

    @Test
    fun argumentReadsAtTheStartOfABranchAndBeforeALaterWriteKeepTheirTypes() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            fun first(x: Any?, f: Boolean, b: Boolean) = enabled(if (f || x is String) x else "")
            fun later(x: Any?, f: Boolean, b: Boolean): Boolean { var a = x; val test = a is String; val result = if (f || test) enabled(a) else b; a = 7; return result }
            fun explicit(x: Any?, f: Boolean, b: Boolean) = enabled(if (f || x is String) x as Any? else "")
        """.trimIndent()
        checkCompoundSelections(
            source, affected = listOf("first", "later"), stable = listOf("explicit"),
            distinguishingInput = "x", otherInputs = listOf(null, 7, ""), originalResult = false, narrowedResult = true,
        )
    }

    @Test
    fun removingTheGuardOfANullableContractCanChangeTheOverload() {
        val source = """
            @file:OptIn(kotlin.contracts.ExperimentalContracts::class)
            import kotlin.contracts.*
            import dev.mutakt.compiler.JavaStrings.enabled
            fun find(x: Any?): String? { contract { returnsNotNull() implies (x is String) }; return x as? String }
            fun detect(x: Any?): Boolean? { contract { returns(true) implies (x is String) }; return x is String }
            fun missing(x: Any?): String? { contract { returns(null) implies (x is String) }; return if (x is String) null else "" }
            fun check(a: String, b: String) = true
            fun pair(a: String, b: String) = true
            fun pair(a: Any?, b: Any?) = false
            fun late(x: Any?, f: Boolean, b: Boolean): Boolean { val y: String?; y = find(x); return if (f && y != null) enabled(x) else b }
            fun chain(x: Any?, f: Boolean, b: Boolean): Boolean { val y = missing(x); val z = y; return if (f && z == null) enabled(x) else b }
            fun boolean(x: Any?, f: Boolean, b: Boolean): Boolean { val y = detect(x); return if (f && y == true) enabled(x) else b }
            fun forced(x: Any?, f: Boolean, b: Boolean): Boolean { val y = detect(x); return if (f && y!!) enabled(x) else b }
            fun receiver(x: Any?, f: Boolean, b: Boolean): Boolean { val y = find(x); return if (f && (y?.isNotEmpty() ?: false)) enabled(x) else b }
            fun twice(x: Any?, f: Boolean, b: Boolean): Boolean { var a: Any? = null; a = "old"; a = x; val y = find(a); return if (f && null != y) enabled(a) else b }
            fun arguments(x: Any?, f: Boolean, b: Boolean): Boolean { val y: Any? = if (b) "other" else null; return if (f && check(x as String, y as String)) pair(x, y) else b }
            fun inspected(x: Any?, f: Boolean, b: Boolean): Boolean { val y = find(x); enabled(x as Any?); return if (f && y != null) enabled(x) else b }
            fun widened(x: Any?, f: Boolean, b: Boolean): Boolean { val y = find(x); return if (f && y != null) !enabled(x as Any?) else b }
        """.trimIndent()
        checkCompoundSelections(
            source, affected = listOf("late", "chain", "boolean", "forced", "receiver", "twice", "arguments", "inspected"),
            stable = listOf("widened"),
            distinguishingInput = "x", otherInputs = listOf(null, 7, ""), originalResult = true, narrowedResult = false,
            operator = "&&",
        )
    }

    @Test
    fun invertingAContractResultComparisonDistinguishesOldAndNewValues() {
        val declarations = """
            @file:OptIn(kotlin.contracts.ExperimentalContracts::class)
            import kotlin.contracts.*
            import dev.mutakt.compiler.JavaStrings.enabled
            fun find(x: Any?): String? { contract { returnsNotNull() implies (x is String) }; return x as? String }
            fun String.findText(x: Any?): String? { contract { returnsNotNull() implies (x is String) }; return x as? String }
            fun detect(x: Any?): Boolean? { contract { returns(true) implies (x is String) }; return x is String }
            fun missing(x: Any?): String? { contract { returns(null) implies (x is String) }; return if (x is String) null else "" }
        """.trimIndent()
        fun checkComparison(operator: String, functions: String, affected: List<String>, stable: List<String>) {
            checkCompoundSelections(
                declarations + "\n" + functions.trimIndent(), affected, stable, "x", listOf(null, 7, ""),
                originalResult = true, narrowedResult = false, operator = operator, distinguishingFlag = false,
            )
        }
        checkComparison("!=", """
            fun direct(x: Any?, f: Boolean, b: Boolean) = if (find(x) != null) enabled(x) else f
            fun selector(x: Any?, f: Boolean, b: Boolean): Boolean { val s = if (b) "yes" else null; return if (s?.findText(x) != null) enabled(x) else f }
            fun alias(x: Any?, f: Boolean, b: Boolean): Boolean { val y = find(x); return if (null != y) enabled(x) else f }
            fun changed(x: Any?, f: Boolean, b: Boolean): Boolean { var a = x; val y = find(a); a = 7; return if (y != null) !enabled(a) else b }
        """, listOf("direct", "selector", "alias"), listOf("changed"))
        checkComparison("==", """
            fun onNull(x: Any?, f: Boolean, b: Boolean) = if (missing(x) == null) enabled(x) else f
            fun boolean(x: Any?, f: Boolean, b: Boolean): Boolean { val y = detect(x); return if (y == true) enabled(x) else f }
            fun receiver(x: Any?, f: Boolean, b: Boolean) = if (find(x)?.length == 1) enabled(x) else f
            fun independent(x: Any?, f: Boolean, b: Boolean): Boolean { val previous = find(x) == null; return if (!(x !is String)) enabled(x) else previous }
            fun widened(x: Any?, f: Boolean, b: Boolean) = if (find(x)?.length == 1) !enabled(x as Any?) else b
        """, listOf("onNull", "boolean", "receiver"), listOf("independent", "widened"))
    }

    @Test
    fun contractsKeepTheirSourceSlotsAfterSignatureLowering() {
        val source = """
            @file:OptIn(kotlin.contracts.ExperimentalContracts::class)
            import kotlin.contracts.*
            import dev.mutakt.compiler.JavaStrings.enabled
            fun Any?.text(): Boolean { contract { returns(true) implies (this@text is String) }; return this is String }
            fun Any?.otherText(y: Any?): Boolean { contract { returns(true) implies (y is String) }; return y is String }
            inline fun <reified T> match(x: Any?): Boolean { contract { returns(true) implies (x is T) }; return x is T }
            fun receiver(x: Any?, f: Boolean, b: Boolean) = if (f || x.text()) enabled(x) else b
            fun regular(x: Any?, f: Boolean, b: Boolean) = if (f || b.otherText(x)) enabled(x) else b
            fun generic(x: Any?, f: Boolean, b: Boolean) = if (f || match<String>(x)) enabled(x) else b
            fun unrelated(x: Any?, f: Boolean, b: Boolean) = if (f || x.otherText("known")) enabled(x) else b
            fun widened(x: Any?, f: Boolean, b: Boolean) = if (f || match<String>(x)) enabled(x as Any?) else b
        """.trimIndent()
        checkCompoundSelections(
            source, affected = listOf("receiver", "regular", "generic"), stable = listOf("unrelated", "widened"),
            distinguishingInput = "x", otherInputs = listOf(null, 3), originalResult = false, narrowedResult = true,
            precedingPlugin = testFilePlugin(dir, LowerContractSignatures::class.java),
        )
    }

    @Test
    fun contractsFollowTheSourceParameterWhenAPluginLowersContextParameters() {
        val source = """
            @file:OptIn(kotlin.contracts.ExperimentalContracts::class)
            import kotlin.contracts.*
            import dev.mutakt.compiler.JavaStrings.enabled
            context(subject: Any?)
            fun fromContext(other: Any?): Boolean {
                contract { returns(true) implies (subject is String) }
                return subject is String
            }
            context(subject: Any?)
            fun fromValue(other: Any?): Boolean {
                contract { returns(true) implies (other is String) }
                return other is String
            }
            context(subject: Any?)
            fun contextRead(f: Boolean, b: Boolean) = if (f || fromContext(b)) enabled(subject) else b
            context(subject: Any?)
            fun independent(f: Boolean, b: Boolean) = if (f || fromValue("known")) enabled(subject) else b
        """.trimIndent()
        checkCompoundSelections(
            source, affected = listOf("contextRead"), stable = listOf("independent"),
            distinguishingInput = "x", otherInputs = listOf(null, 7), originalResult = false, narrowedResult = true,
            precedingPlugin = testFilePlugin(dir, LowerContextParameters::class.java),
        )
    }

    @Test
    fun memberContractsCountTheDispatchReceiverSeparately() {
        val source = """
            @file:OptIn(kotlin.contracts.ExperimentalContracts::class)
            import kotlin.contracts.*
            import dev.mutakt.compiler.JavaStrings.enabled
            class Checks {
                fun matches(x: Any?): Boolean {
                    contract { returns(true) implies (x is String) }
                    return x is String
                }
            }
            fun member(x: Any?, f: Boolean, b: Boolean) = if (f || Checks().matches(x)) enabled(x) else b
            fun unrelated(x: Any?, f: Boolean, b: Boolean) = if (f || Checks().matches("text")) enabled(x) else b
        """.trimIndent()
        checkCompoundSelections(
            source, affected = listOf("member"), stable = listOf("unrelated"),
            distinguishingInput = "x", otherInputs = listOf(null, 7), originalResult = false, narrowedResult = true,
        )
    }

    @Test
    fun losingFunctionMetadataMustNotMakeADependentUnitCallRemovable() {
        val source = """
            @file:OptIn(kotlin.contracts.ExperimentalContracts::class)
            import kotlin.contracts.*
            import dev.mutakt.compiler.JavaStrings.enabled
            fun ensureText(x: Any?) { contract { returns() implies (x is String) }; require(x is String) }
            fun dependent(x: Any?): Boolean { ensureText(x); return enabled(x) }
            fun independent(x: Any?): Boolean { ensureText("ok"); return enabled(x) }
        """.trimIndent()
        val catalog = File(dir, "sites.tsv")
        val plugin = testFilePlugin(dir, HideContractMetadata::class.java)
        val measured = compile(source, catalog, precedingPlugin = plugin)
        val deleted = compile(source.replace("ensureText(x);", ""), enabled = false)
        assertEquals(true, measured.call("dependent", "text"))
        assertEquals(false, deleted.call("dependent", "text"))
        assertEquals(listOf(source.position("fun dependent", "ensureText")), skipped("RemoveUnitCall"))
        val calls = MutantCatalog.read(catalog).filter { it.operator == "RemoveUnitCall" }
        assertEquals(listOf(source.position("fun independent", "ensureText")), calls.map { it.line to it.column })
    }

    @Test
    fun comparisonsPassedToAnOrdinaryCallDoNotEstablishALaterSmartCast() {
        val source = """
            fun echo(value: Boolean) = value
            fun structural(x: Any?, f: Boolean, b: Boolean): Boolean { val saved = f || echo(x == null); require(x is String); return if (saved) x.isNotEmpty() else b }
            fun identity(x: Any?, f: Boolean, b: Boolean): Boolean { val saved = f || echo(x === null); require(x is String); return if (saved) x.isNotEmpty() else b }
            fun negated(x: Any?, f: Boolean, b: Boolean): Boolean { val saved = f || echo(!(x == null)); require(x is String); return if (saved) x.isNotEmpty() else b }
        """.trimIndent()
        checkCompoundSelections(
            source, affected = emptyList(), stable = listOf("structural", "identity", "negated"),
            distinguishingInput = "text", otherInputs = listOf(null, 7, ""), originalResult = true, narrowedResult = true,
        )
    }

    @Test
    fun aBooleanSmartCastUsedOnlyOnTheLeftDoesNotDependOnTheLogicalOperator() {
        val source = """
            fun nonNull(x: Boolean?, f: Boolean, b: Boolean): Boolean { requireNotNull(x); return x || f }
            fun typed(x: Any?, f: Boolean, b: Boolean): Boolean { require(x is Boolean); return x || f }
        """.trimIndent()
        checkCompoundSelections(
            source, affected = emptyList(), stable = listOf("nonNull", "typed"),
            distinguishingInput = true, otherInputs = listOf(null, false), originalResult = true, narrowedResult = true,
        )
    }

    @Test
    fun anIndependentWhenExitPreservesEarlierLogicalEditsJustLikeAnIfExit() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            fun byIf(x: Any?, f: Boolean, b: Boolean): Boolean { val saved = f || x is String; if (x !is String) return b; return if (saved) enabled(x) else false }
            fun byWhen(x: Any?, f: Boolean, b: Boolean): Boolean { val saved = f || x is String; when { x !is String -> return b }; return if (saved) enabled(x) else false }
            fun byElse(x: Any?, f: Boolean, b: Boolean): Boolean { val saved = f || x is String; when { x is String -> Unit; else -> return b }; return if (saved) enabled(x) else false }
        """.trimIndent()
        checkCompoundSelections(
            source, affected = emptyList(), stable = listOf("byIf", "byWhen", "byElse"),
            distinguishingInput = "text", otherInputs = listOf(null, 7, ""), originalResult = true, narrowedResult = true,
        )
    }

    @Test
    fun contextParametersAreDistinctFromExtensionReceiversAndRegularArguments() {
        val source = """
            @file:OptIn(kotlin.contracts.ExperimentalContracts::class)
            import kotlin.contracts.*
            import dev.mutakt.compiler.JavaStrings.enabled
            context(value: Any?)
            fun test(take: Boolean): Boolean {
                contract { returns(true) implies (value is String && take) }
                return if (take) value is String else false
            }
            context(value: Any?)
            fun check(x: Any?): Boolean { contract { returns(true) implies (x is String) }; return x is String }
            context(value: Any?)
            fun Any?.own(): Boolean { contract { returns(true) implies (this@own is String) }; return this is String }
            context(value: Any?)
            fun Boolean.extra(): Boolean { contract { returns(true) implies (value is String) }; return value is String }
            context(value: Any?)
            fun implicit(f: Boolean, b: Boolean) = if (f || test(b)) enabled(value) else b
            context(value: Any?)
            fun regular(f: Boolean, b: Boolean) = if (f || check(value)) enabled(value) else b
            context(value: Any?)
            fun receiver(f: Boolean, b: Boolean) = if (f || value.own()) enabled(value) else b
            context(value: Any?)
            fun extension(f: Boolean, b: Boolean) = if (f || b.extra()) enabled(value) else b
            context(value: Any?)
            fun other(f: Boolean, b: Boolean) = if (f || check("x")) enabled(value) else b
            context(value: Any?)
            fun otherReceiver(f: Boolean, b: Boolean) = if (f || "x".own()) enabled(value) else b
            context(value: Any?)
            fun widened(f: Boolean, b: Boolean) = if (f || test(b)) enabled(value as Any?) else b
        """.trimIndent()
        checkCompoundSelections(
            source, affected = listOf("implicit", "regular", "receiver", "extension"),
            stable = listOf("other", "otherReceiver", "widened"),
            distinguishingInput = "x", otherInputs = listOf(null, 7), originalResult = false, narrowedResult = true,
        )
    }

    @Test
    fun nullableContractsRespectTheObservedResultAndOmittedArguments() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            import kotlin.contracts.*
            @OptIn(ExperimentalContracts::class)
            fun detect(x: Any?): Boolean? {
                contract { returns(true) implies (x !is String); returns(false) implies (x is String) }
                return if (x == null) null else x !is String
            }
            @OptIn(ExperimentalContracts::class)
            fun optional(x: Any? = null, b: Boolean = true): Boolean {
                contract { returns(true) implies b; returns(true) implies (x != null); returns(true) implies (x is String) }
                return if (b) x is String else false
            }
            @OptIn(ExperimentalContracts::class)
            fun accepts(x: Any?): Boolean {
                contract { returns(true) implies (x is String?); returns(false) implies (x !is String?) }
                return x is String?
            }
            @OptIn(ExperimentalContracts::class)
            fun constant(x: Boolean): Boolean { contract { returns(true) implies true }; return x }
            @OptIn(ExperimentalContracts::class)
            fun present(x: Any?): Boolean { contract { returns(true) implies (x != null) }; return x != null }
            fun match(x: Any?, f: Boolean, b: Boolean) = if (f || detect(x) == false) enabled(x) else b
            fun nullableType(x: Any?, f: Boolean, b: Boolean) = if (f || accepts(x)) enabled(x) else b
            fun supplied(x: Any?, f: Boolean, b: Boolean) = if (f || optional(x)) enabled(x) else b
            fun mismatch(x: Any?, f: Boolean, b: Boolean) = if (f || detect(x) != true) enabled(x) else b
            fun omitted(x: Any?, f: Boolean, b: Boolean) = if (f || optional()) enabled(x) else false
            fun unrelated(x: Any?, f: Boolean, b: Boolean) = if (f || constant(b)) enabled(x) else b
            fun typeResult(x: Any?, f: Boolean, b: Boolean) = if (f || present(x is String)) enabled(x) else b
            fun defaulted(x: Any?, f: Boolean, b: Boolean) = if (f || present((x as? String) ?: "other")) enabled(x) else b
        """.trimIndent()
        checkCompoundSelections(
            source, affected = listOf("match", "nullableType", "supplied"),
            stable = listOf("mismatch", "omitted", "unrelated", "typeResult", "defaulted"),
            distinguishingInput = "x", otherInputs = listOf(null, 7), originalResult = false, narrowedResult = true,
        )
    }

    @Test
    fun anAliasedContractTypeCanSelectANarrowerOverload() {
        val source = """
            @file:OptIn(kotlin.contracts.ExperimentalContracts::class)
            import kotlin.contracts.*
            import dev.mutakt.compiler.JavaStrings.enabled
            typealias Text = String
            typealias Label = Text
            fun isLabel(x: Any?): Boolean {
                contract { returns(true) implies (x is Label) }
                return x is Label
            }
            fun narrowed(x: Any?, f: Boolean, b: Boolean) = if (f || isLabel(x)) enabled(x) else b
            fun widened(x: Any?, f: Boolean, b: Boolean) = if (f || isLabel(x)) enabled(x as Any?) else b
        """.trimIndent()
        checkCompoundSelections(
            source, affected = listOf("narrowed"), stable = listOf("widened"),
            distinguishingInput = "label", otherInputs = listOf(null, 7), originalResult = false, narrowedResult = true,
        )
    }

    @Test
    fun definitelyNonNullContractsNarrowNullableTypeArguments() {
        val source = """
            @file:OptIn(kotlin.contracts.ExperimentalContracts::class)
            import kotlin.contracts.*
            import dev.mutakt.compiler.JavaStrings.checked
            inline fun <reified T> matches(x: Any?): Boolean {
                contract { returns(true) implies (x is (T & Any)) }
                return if (x == null) false else x is T
            }
            inline fun <reified T> accepts(x: Any?): Boolean {
                contract { returns(true) implies (x is T) }
                return x is T
            }
            fun generic(x: Any?, f: Boolean, b: Boolean) = if (f || matches<String?>(x)) checked(x) else b
            fun nullable(x: String?, f: Boolean, b: Boolean) = if (f || matches<String?>(x)) checked(x) else b
            fun ordinary(x: String?, f: Boolean, b: Boolean) = if (f || accepts<String?>(x)) checked(x) else b
            fun widened(x: Any?, f: Boolean, b: Boolean) = if (f || matches<String?>(x)) checked(x as Any?) else b
        """.trimIndent()
        checkCompoundSelections(
            source, affected = listOf("generic", "nullable"), stable = listOf("ordinary", "widened"),
            distinguishingInput = "x", otherInputs = listOf(null, ""), originalResult = false, narrowedResult = true,
        )
    }

    @Test
    fun loopConditionCanNarrowAReadAfterTheLoop() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            fun afterDo(x: Any?, f: Boolean, b: Boolean): Boolean { var n = 0; do { if (++n > 1) return b } while (f && x !is String); return enabled(x) }
            fun afterWhile(x: Any?, f: Boolean, b: Boolean): Boolean { while (f && x !is String) return b; return enabled(x) }
            fun nested(x: Any?, f: Boolean, b: Boolean): Boolean { var n = 0; do { while (b) break; if (++n > 1) return b } while (f && x !is String); return enabled(x) }
            fun next(x: Any?, f: Boolean, b: Boolean): Boolean { var n = 0; do { if (++n > 1) return b; if (b) continue } while (f && x !is String); return enabled(x) }
            fun early(x: Any?, f: Boolean, b: Boolean): Boolean { var n = 0; do { if (!f) break; if (++n > 1) return b } while (f && x !is String); return enabled(x) }
            fun inWhile(x: Any?, f: Boolean, b: Boolean): Boolean { while (f && x !is String) { if (b) break; return false }; return enabled(x) }
            fun labelled(x: Any?, f: Boolean, b: Boolean): Boolean { var n = 0; outer@ do { while (b) break@outer; if (++n > 1) return b } while (f && x !is String); return enabled(x) }
            fun widened(x: Any?, f: Boolean, b: Boolean): Boolean { var n = 0; do { if (++n > 1) return b } while (f && x !is String); return enabled(x as Any?) }
        """.trimIndent()
        checkCompoundSelections(
            source, affected = listOf("afterDo", "afterWhile", "nested", "next"),
            stable = listOf("early", "inWhile", "labelled", "widened"),
            distinguishingInput = "x", otherInputs = listOf(null, 7), originalResult = false, narrowedResult = true,
            operator = "&&", distinguishingFlag = false,
        )
    }

    @Test
    fun emptyLoopBodiesAndUnreachableTestsPreserveTheReachableCalls() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            fun emptyDo(x: Any?, f: Boolean): Boolean { do while (f && x !is String); return enabled(x) }
            fun emptyWhile(x: Any?, f: Boolean): Boolean { while (f && x !is String); return enabled(x) }
            fun returns(x: Any?, f: Boolean): Boolean { do { return f } while (f && x !is String); return enabled(x) }
            fun noExit(x: Any?, f: Boolean): Boolean { while (true) { if (f || x is String) return true; return false }; return enabled(x) }
        """.trimIndent()
        val catalog = File(dir, "sites.tsv")
        val original = compile(source, enabled = false)
        val hand = compile(source.replace("f && x !is", "f || x !is").replace("f || x is", "f && x is"), enabled = false)
        val instrumented = compile(source, catalog)
        // These inputs terminate even when the empty loop condition is changed.
        for (name in listOf("emptyDo", "emptyWhile")) {
            assertEquals(false, original.call(name, "text", false))
            assertEquals(false, instrumented.call(name, "text", false))
            assertEquals(true, hand.call(name, "text", false))
        }
        assertEquals(listOf(source.position("fun emptyDo", "&&"), source.position("fun emptyWhile", "&&")), skipped("ReplaceLogical"))
        val kept = MutantCatalog.read(catalog).single { it.operator == "ReplaceLogical" }
        assertEquals(source.position("fun noExit", "||"), kept.line to kept.column)
        for (flag in listOf(false, true)) {
            assertEquals(flag, instrumented.call("returns", null, flag))
            assertEquals(original.call("noExit", null, flag), instrumented.call("noExit", null, flag))
        }
        activeMutant = kept.id
        assertEquals(hand.call("noExit", null, true), instrumented.call("noExit", null, true))
    }

    @Test
    fun onlyFactsCommonToAllLoopExitsReachTheNextCall() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            fun direct(x: Any?, f: Boolean, b: Boolean): Boolean { while (true) { if (f || x is String) break; return false }; return enabled(x) }
            fun conditional(x: Any?, f: Boolean, b: Boolean): Boolean { do { if (f || x is String) break; return false } while (b); return enabled(x) }
            fun labelled(x: Any?, f: Boolean, b: Boolean): Boolean { outer@ while (true) { while (true) { if (f || x is String) break@outer; return false } }; return enabled(x) }
            fun choice(x: Any?, f: Boolean, b: Boolean): Boolean { while (true) { when { f || x is String -> break; else -> return false } }; return enabled(x) }
            fun both(x: Any?, f: Boolean, b: Boolean): Boolean { while (true) { if (b) { if (f || x is String) break; return false }; if (x is String) break; return false }; return enabled(x) }
            fun inBody(x: Any?, f: Boolean, b: Boolean): Boolean { while (f || x is String) { if (!b) break; return enabled(x) }; return false }
            fun otherExit(x: Any?, f: Boolean, b: Boolean): Boolean { while (true) { if (!b) break; if (f || x is String) break; return false }; return enabled(x) }
            fun maySkip(x: Any?, f: Boolean, b: Boolean): Boolean { while (b) { if (f || x is String) break; return false }; return enabled(x) }
            fun fallThrough(x: Any?, f: Boolean, b: Boolean): Boolean { do { if (f || x is String) break } while (false); return enabled(x) }
            fun widened(x: Any?, f: Boolean, b: Boolean): Boolean { while (true) { if (f || x is String) break; return b }; return enabled(x as Any?) }
        """.trimIndent()
        checkCompoundSelections(
            source, affected = listOf("direct", "conditional", "labelled", "choice", "both", "inBody"),
            stable = listOf("otherExit", "maySkip", "fallThrough", "widened"),
            distinguishingInput = "x", otherInputs = listOf(null, 7), originalResult = false, narrowedResult = true,
        )
    }

    @Test
    fun aContinueMayBypassAGuardButStillEvaluatesTheDoWhileCondition() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            fun after(x: Any?, f: Boolean, b: Boolean): Boolean { do { if (f && x !is String) return b; if (b) continue } while (false); return enabled(x) }
            fun beforeBreak(x: Any?, f: Boolean, b: Boolean): Boolean { do { if (f && x !is String) return b; if (b) break } while (false); return enabled(x) }
            fun afterReturn(x: Any?, f: Boolean, b: Boolean): Boolean { while (true) { if (f && x !is String) return b; break }; return enabled(x) }
            fun early(x: Any?, f: Boolean, b: Boolean): Boolean { do { if (b) continue; if (f && x !is String) return true } while (false); return enabled(x) }
        """.trimIndent()
        checkCompoundSelections(
            source, affected = listOf("after", "beforeBreak", "afterReturn"), stable = listOf("early"),
            distinguishingInput = "x", otherInputs = listOf(null, 7), originalResult = false, narrowedResult = true,
            operator = "&&", distinguishingFlag = false,
        )
    }

    private fun checkCompoundSelections(
        source: String, affected: List<String>, stable: List<String>, distinguishingInput: Any, otherInputs: List<Any?>,
        originalResult: Any, narrowedResult: Any, operator: String = "||", distinguishingFlag: Boolean = true,
        precedingPlugin: File? = null,
    ) {
        val catalog = File(dir, "sites.tsv")
        val original = compile(source, enabled = false)
        // Each sample has one occurrence of the selected operator and calls no other sample.
        val replacement = mapOf("||" to "&&", "&&" to "||", "==" to "!=", "!=" to "==").getValue(operator)
        val mutation = if (operator == "==" || operator == "!=") "NegateEquality" else "ReplaceLogical"
        val edited = compile(source.replace(operator, replacement), enabled = false)
        val instrumented = compile(source, catalog, precedingPlugin = precedingPlugin)
        for (name in affected + stable) {
            assertEquals(originalResult, original.call(name, distinguishingInput, distinguishingFlag, true), name)
            val expected = if (name in affected) narrowedResult else originalResult
            assertEquals(expected, edited.call(name, distinguishingInput, distinguishingFlag, true), name)
        }
        val logical = MutantCatalog.read(catalog).filter { it.operator == mutation }.associateBy { it.line to it.column }
        assertEquals(affected.map { source.position("fun $it(", operator) }, skipped(mutation))
        assertEquals(stable.map { source.position("fun $it(", operator) }.toSet(), logical.keys)
        for (name in affected + stable) {
            fun outcomes(loader: ClassLoader) = (otherInputs + distinguishingInput).flatMap { value ->
                listOf(false, true).flatMap { flag -> listOf(false, true).map { take -> loader.outcome(name, value, flag, take) } }
            }
            activeMutant = NO_MUTANT
            assertEquals(outcomes(original), outcomes(instrumented), name)
            if (name in stable) {
                activeMutant = logical.getValue(source.position("fun $name(", operator)).id
                assertEquals(outcomes(edited), outcomes(instrumented), name)
            }
        }
    }

    @Test
    fun replacingAReceiverInvalidatesFactsAboutItsNestedProperties() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            class Box(val key: Any?)
            class Holder(val box: Box)
            fun replaced(x: Any?, f: Boolean, b: Boolean): Boolean { var h = Holder(Box(x)); val test = h.box.key is String; h = Holder(Box(7)); return if (f || test) enabled(h.box.key) else b }
            fun retained(x: Any?, f: Boolean, b: Boolean): Boolean { val h = Holder(Box(x)); val test = h.box.key is String; return if (f || test) enabled(h.box.key) else b }
        """.trimIndent()
        checkCompoundSelections(
            source, affected = listOf("retained"), stable = listOf("replaced"),
            distinguishingInput = "x", otherInputs = listOf(null, 3), originalResult = false, narrowedResult = true,
        )
    }

    @Test
    fun narrowedBackingFieldsCanChangeTheOverloadInInstanceAndTopLevelGetters() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            class Holder(val flag: Boolean) {
                val key: Any? = "instance"
                    get() = if (flag || field is String) enabled(field) else false
            }
            var gate = false
            val shared: Any? = "shared"
                get() = if (gate || field is String) enabled(field) else false
            fun instance(f: Boolean) = Holder(f).key
            fun topLevel(f: Boolean): Any? { gate = f; return shared }
        """.trimIndent()
        val catalog = File(dir, "sites.tsv")
        val original = compile(source, enabled = false)
        val edited = compile(source.replace("||", "&&"), enabled = false)
        val instrumented = compile(source, catalog)
        for (name in listOf("instance", "topLevel")) {
            assertEquals(false, original.call(name, true), name)
            assertEquals(true, edited.call(name, true), name)
            for (flag in listOf(true, false)) {
                assertEquals(original.call(name, flag), instrumented.call(name, flag), name)
            }
        }
        assertEquals(emptyList<Int>(), MutantCatalog.read(catalog).filter { it.operator == "ReplaceLogical" }.map { it.line })
        assertEquals(listOf(source.position("flag ||", "||"), source.position("gate ||", "||")), skipped("ReplaceLogical"))
    }

    @Test
    fun logicalEditsPreserveTheOwnerOfAHiddenJavaField() {
        val source = """
            import dev.mutakt.compiler.JavaFieldFixture
            fun narrowed(x: JavaFieldFixture, flag: Boolean) = if (flag || x is JavaFieldFixture.Child) x.number else -1
            fun widened(x: JavaFieldFixture, flag: Boolean) = if (flag || x is JavaFieldFixture.Child) (x as JavaFieldFixture).number else -1
        """.trimIndent()
        val catalog = File(dir, "sites.tsv")
        val original = compile(source, enabled = false)
        val edited = compile(source.replace("||", "&&"), enabled = false)
        val instrumented = compile(source, catalog)
        val child = JavaFieldFixture.Child()
        assertEquals(7, original.call("narrowed", child, true))
        assertEquals(11, edited.call("narrowed", child, true))
        val logical = MutantCatalog.read(catalog).filter { it.operator == "ReplaceLogical" }
        assertEquals(listOf(source.position("fun narrowed", "||")), skipped("ReplaceLogical"))
        assertEquals(listOf(source.position("fun widened", "||")), logical.map { it.line to it.column })
        for (input in listOf(JavaFieldFixture(3), child)) for (flag in listOf(false, true)) {
            activeMutant = NO_MUTANT
            for (name in listOf("narrowed", "widened")) {
                assertEquals(original.call(name, input, flag), instrumented.call(name, input, flag))
            }
            activeMutant = logical.single().id
            assertEquals(edited.call("widened", input, flag), instrumented.call("widened", input, flag))
        }
    }

    @Test
    fun overloadAfterAnExplicitIfElseExitKeepsItsSourceMeaning() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            @Suppress("mutakt") fun mark() = Unit
            fun exitsOnTrue(x: Any?, flag: Boolean): Boolean {
                if (flag && x !is String) return false else mark()
                return enabled(x)
            }
            fun exitsOnFalse(x: Any?, flag: Boolean): Boolean {
                if (flag || x is String) mark() else return false
                return enabled(x)
            }
            fun fixedType(x: Any?, flag: Boolean): Boolean {
                if (flag || x is String) mark() else return false
                return enabled(x as Any?)
            }
        """.trimIndent()
        val original = compile(source, enabled = false)
        val edits = source.lines().joinToString("\n") { line ->
            if ("&&" in line) line.replace("&&", "||") else line.replace("||", "&&")
        }
        val hand = compile(edits, enabled = false)
        val catalog = File(dir, "sites.tsv")
        val instrumented = compile(source, catalog)
        for ((name, flag) in listOf("exitsOnTrue" to false, "exitsOnFalse" to true)) {
            assertEquals(false, original.call(name, "x", flag), name)
            assertEquals(false, instrumented.call(name, "x", flag), name)
            assertEquals(true, hand.call(name, "x", flag), name)
        }
        assertEquals(listOf(4 to 14, 8 to 14), skipped("ReplaceLogical"))
        val logical = MutantCatalog.read(catalog).single { it.operator == "ReplaceLogical" }
        assertEquals(12 to 14, logical.line to logical.column)
        activeMutant = logical.id
        for (input in listOf(null, 7, "x")) for (flag in listOf(false, true)) {
            assertEquals(hand.call("fixedType", input, flag), instrumented.call("fixedType", input, flag))
        }
    }

    @Test
    fun onlyTheExplicitUpcastIsIndependentOfTheGuard() {
        val source = """
            fun boxed(x: Any?, f: Boolean) = if (x is Int && f) (x as Any?).toString() else "other"
            fun checked(x: Any?, f: Boolean) = if (x is String && f) (x as CharSequence).length.toString() else "other"
            fun widened(x: Any?, f: Boolean) = if (x is String && f) (x as Any?).toString() else "other"
        """.trimIndent()
        val catalog = File(dir, "sites.tsv")
        val original = compile(source, enabled = false)
        val edited = compile(source.replace("&&", "||"), enabled = false)
        val instrumented = compile(source, catalog)
        val sites = MutantCatalog.read(catalog).filter { it.operator == "ReplaceLogical" }
        assertEquals(listOf(3), sites.map { it.line })
        assertEquals(listOf(1, 2), skipped("ReplaceLogical").map { it.first })
        for (x in listOf("abc", null, 3, StringBuilder("xy"))) for (flag in listOf(false, true)) {
            activeMutant = NO_MUTANT
            for (name in listOf("boxed", "checked", "widened")) {
                assertEquals(original.outcome(name, x, flag), instrumented.outcome(name, x, flag), name)
            }
            activeMutant = sites.single().id
            assertEquals(edited.outcome("widened", x, flag), instrumented.outcome("widened", x, flag))
        }
    }

    @Test
    fun conditionsWithTwoReturningArmsDoNotProveFactsForTheNextCall() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            fun choose(x: Any?, f: Boolean): Boolean {
                if (f && (if (x is String) return true else return false)) return false
                return enabled(x)
            }
            fun exit(x: Any?, f: Boolean): Boolean {
                if (x is String && f) return enabled(x) else return false
                return enabled(x)
            }
        """.trimIndent()
        val catalog = File(dir, "sites.tsv")
        val original = compile(source, enabled = false)
        val edited = compile(source.replace("&&", "||"), enabled = false)
        val instrumented = compile(source, catalog)
        val site = MutantCatalog.read(catalog).single { it.operator == "ReplaceLogical" }
        assertEquals(3, site.line)
        assertEquals(listOf(7), skipped("ReplaceLogical").map { it.first })
        for (x in listOf(null, 3, "x")) for (flag in listOf(true, false)) {
            activeMutant = NO_MUTANT
            for (name in listOf("exit", "choose")) {
                assertEquals(original.call(name, x, flag), instrumented.call(name, x, flag), name)
            }
            activeMutant = site.id
            assertEquals(edited.call("choose", x, flag), instrumented.call("choose", x, flag))
        }
    }

    @Test
    fun anExplicitNonNullAssertionKeepsTheLogicalEditEligible() {
        val source = """
            fun asserted(x: Int?, flag: Boolean): Int = if (flag || x != null) x!! else -1
            fun widened(x: Int?, flag: Boolean): Int = if (flag || x != null) (x as Int?)!! else -1
        """.trimIndent()
        val catalog = File(dir, "sites.tsv")
        val original = compile(source, enabled = false)
        val edited = compile(source.replace("||", "&&"), enabled = false)
        val instrumented = compile(source, catalog)
        val logical = MutantCatalog.read(catalog).filter { it.operator == "ReplaceLogical" }
            .associateBy { it.line to it.column }
        val functions = listOf("asserted", "widened")
        assertEquals(functions.map { source.position("fun $it", "||") }.toSet(), logical.keys)
        for (name in functions) {
            fun outcomes(loader: ClassLoader) = listOf(null, 0, 3).flatMap { value ->
                listOf(false, true).map { flag -> loader.outcome(name, value, flag) }
            }
            activeMutant = NO_MUTANT
            assertEquals(outcomes(original), outcomes(instrumented), name)
            activeMutant = logical.getValue(source.position("fun $name", "||")).id
            assertEquals(outcomes(edited), outcomes(instrumented), name)
        }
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
    fun `removing a call that records a type check preserves the later independent guard`() {
        val source = """
            @Suppress("mutakt") fun record(value: Boolean, trace: MutableList<Boolean>) { trace.add(value) }
            fun measure(x: Any?, trace: MutableList<Boolean>): Int {
                record(x is String, trace)
                require(x is String)
                return x.length
            }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val original = compile(source, enabled = false)
        val measured = compile(source, catalog)
        val hand = compile(source.replace("record(x is String, trace)", "Unit"), enabled = false)
        val calls = MutantCatalog.read(catalog).filter { it.operator == "RemoveUnitCall" }
        assertEquals(listOf(source.position("record(x", "record")), calls.map { it.line to it.column })
        fun measure(loader: ClassLoader, input: Any?): Pair<Any?, List<Boolean>> {
            val trace = mutableListOf<Boolean>()
            return loader.outcome("measure", input, trace) to trace
        }
        for (input in listOf("ab", null)) {
            activeMutant = NO_MUTANT
            val ordinary = measure(original, input)
            assertEquals(listOf(input is String), ordinary.second)
            assertEquals(ordinary, measure(measured, input))
            val deleted = measure(hand, input)
            assertEquals(ordinary.first to emptyList<Boolean>(), deleted)
            activeMutant = calls.single().id
            assertEquals(deleted, measure(measured, input))
        }
    }

    @Test
    fun logicalEditsCheckNarrowingInOperandsAndInTheFollowingBranches() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            class Box(val key: Any?)
            fun narrowed(x: Any?) = x is String && enabled(x)
            fun assigned(x: Any?): Boolean { val result: Boolean; result = x is String && enabled(x); return result }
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
            fun afterNullExit(x: String?, flag: Boolean): Int { if (x == null) return 0; return if (x.isNotEmpty() && flag) x.length else -1 }
            fun composite(a: String?, b: String?, flag: Boolean): Int {
                if (a == null || b == null) return 0
                return if (a.hashCode() != 0 && flag) b.hashCode() else -1
            }
            fun onlyNonNull(x: Any?): Boolean { if (x != null) return x is String && enabled(x); return false }
            fun reassigned(x: Any?, replacement: Any?): Boolean { var key = x; if (key is String) { key = replacement; return key is String && enabled(key) }; return false }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val instrumented = compile(source, catalog)
        val original = compile(source, enabled = false)
        val manual = compile(source.replace("&&", "||"), enabled = false)
        assertEquals(false, manual.call("narrowed", null))
        assertEquals(false, manual.call("assigned", null))
        assertEquals(true, instrumented.call("assigned", "x"))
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
        val afterNullExit = source.position("fun afterNullExit", "&&")
        val afterComposite = source.position("a.hashCode()", "&&")
        assertEquals(listOf(stable, independent, checkedAgain, afterNullExit, afterComposite), mutants.map { it.line to it.column })
        activeMutant = mutants.single { it.line == stable.first }.id
        assertEquals(stableResults(manual), stableResults(instrumented))
        activeMutant = mutants.single { it.line == independent.first }.id
        assertEquals(true, manual.call("independent", "x", false))
        assertEquals(manual.call("independent", "x", false), instrumented.call("independent", "x", false))
        activeMutant = mutants.single { it.line == checkedAgain.first }.id
        assertEquals(true, original.call("checkedAgain", "x"))
        assertEquals(false, manual.call("checkedAgain", "x"))
        assertEquals(manual.call("checkedAgain", "x"), instrumented.call("checkedAgain", "x"))
        activeMutant = mutants.single { it.line == afterNullExit.first }.id
        assertEquals(-1, original.call("afterNullExit", "abc", false))
        assertEquals(3, manual.call("afterNullExit", "abc", false))
        assertEquals(manual.call("afterNullExit", "abc", false), instrumented.call("afterNullExit", "abc", false))
        val guardEdit = compile(source.replace("a == null || b == null", "a == null && b == null"), enabled = false)
        assertEquals(0, original.outcome("composite", null, "b", true))
        assertEquals(-1, guardEdit.outcome("composite", null, "b", true))
        activeMutant = mutants.single { it.line == afterComposite.first }.id
        assertEquals(-1, original.outcome("composite", "a", "b", false))
        assertEquals("b".hashCode(), manual.outcome("composite", "a", "b", false))
        assertEquals(manual.outcome("composite", "a", "b", false), instrumented.outcome("composite", "a", "b", false))
        val affected = listOf(
            "narrowed" to "&&", "inverse" to "||", "inBranch" to "&&", "fromRight" to "&&", "afterExit" to "||",
            "assigned" to "&&", "inLoop" to "&&", "property" to "&&", "whenGuard" to "&&",
            "onlyNonNull" to "&&", "reassigned" to "&&",
        )
        val expectedSkips = affected.map { (name, op) -> source.position("fun " + name, op) } +
            source.position("a == null || b == null", "||")
        assertEquals(expectedSkips.sortedBy { it.first }, skipped("ReplaceLogical"))
    }

    @Test
    fun shortCircuitEditsKeepSmartCastsEstablishedWhileEvaluatingCallReceiversAndArguments() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            fun accepts(x: String) = x.isNotEmpty()
            fun acceptsAny(x: Any?) = x != null
            fun String.accepted() = isNotEmpty()
            fun assertedStdlib(x: String?, flag: Boolean): Int = if (flag && x!!.isNotEmpty()) x.hashCode() else -1
            fun assertedReceiver(x: String?, flag: Boolean): Int = if (flag && x!!.accepted()) x.hashCode() else -1
            fun assertedArgument(x: String?, flag: Boolean): Int = if (flag && accepts(x!!)) x.hashCode() else -1
            fun castReceiver(x: Any?, flag: Boolean): Boolean = if (flag && (x as String).isNotEmpty()) enabled(x) else false
            fun castArgument(x: Any?, flag: Boolean): Boolean = if (flag && accepts(x as String)) enabled(x) else false
            fun requiredArgument(x: String?, flag: Boolean): Int = if (flag && accepts(requireNotNull(x))) x.hashCode() else -1
            fun elvisExit(x: String?, flag: Boolean): Int { return if (flag && accepts(x ?: return -1)) x.hashCode() else -1 }
            fun conditionalExit(x: String?, flag: Boolean): Int { return if (flag && accepts(if (x == null) return -1 else x)) x.hashCode() else -1 }
            class Features(val isVar: Boolean)
            fun ordinaryCall(input: Any?, flag: Boolean): Boolean {
                var x = input
                if (x === Unit) x = null
                val gate = flag && acceptsAny(x)
                return if (x is String) gate && x.length > 0 else gate
            }
            fun ordinaryGetter(seed: Int, flag: Boolean): Boolean {
                var x: Any = if (seed == 0) Features(true) else "x"
                if (seed < 0) x = Features(false)
                return when (x) { is Features -> flag && x.isVar; is String -> x.isNotEmpty(); else -> false }
            }
        """.trimIndent()
        val catalog = File(dir, "sites.tsv")
        val plain = compile(source, enabled = false)
        val instrumented = compile(source, catalog)
        val hand = compile(source.replace("flag &&", "flag ||"), enabled = false)
        val assertions = listOf("assertedStdlib", "assertedReceiver", "assertedArgument")
        val casts = listOf("castReceiver", "castArgument")
        for (name in assertions) {
            val original = plain.outcome(name, null, true)
            assertEquals(NullPointerException::class.java, (original as? Thrown)?.type, name)
            assertEquals(original, instrumented.outcome(name, null, true), name)
            assertEquals(0, hand.outcome(name, null, true), name)
        }
        for (name in casts) {
            val original = plain.outcome(name, 42, true)
            assertEquals(ClassCastException::class.java, (original as? Thrown)?.type, name)
            assertEquals(original, instrumented.outcome(name, 42, true), name)
            assertEquals(false, hand.outcome(name, 42, true), name)
        }
        val required = plain.outcome("requiredArgument", null, true)
        assertEquals(IllegalArgumentException::class.java, (required as? Thrown)?.type)
        assertEquals(required, instrumented.outcome("requiredArgument", null, true))
        assertEquals(0, hand.outcome("requiredArgument", null, true))
        val exits = listOf("elvisExit", "conditionalExit")
        for (name in exits) {
            assertEquals(-1, plain.outcome(name, null, true), name)
            assertEquals(-1, instrumented.outcome(name, null, true), name)
            assertEquals(0, hand.outcome(name, null, true), name)
        }
        val affected = (assertions + casts + "requiredArgument" + exits).map { source.position("fun $it(", "&&") }
        val logical = MutantCatalog.read(catalog).filter { it.operator == "ReplaceLogical" }
        assertEquals(emptySet<Pair<Int, Int>>(), logical.map { it.line to it.column }.intersect(affected.toSet()))
        assertEquals(affected, skipped("ReplaceLogical"))
        val healthy = mapOf("ordinaryCall" to "val gate =", "ordinaryGetter" to "is Features ->")
        for ((name, marker) in healthy) {
            val position = source.position(marker, "&&")
            val selected = logical.single { (it.line to it.column) == position }
            val input = if (name == "ordinaryCall") "x" else 0
            activeMutant = NO_MUTANT
            assertEquals(false, plain.outcome(name, input, false), name)
            assertEquals(false, instrumented.outcome(name, input, false), name)
            assertEquals(true, hand.outcome(name, input, false), name)
            activeMutant = selected.id
            assertEquals(true, instrumented.outcome(name, input, false), name)
        }
    }

    @Test
    fun `a smart cast can change which vararg overload is called`() {
        val source = """
            fun pick(vararg values: Any?) = false
            fun pick(vararg values: String) = true
            fun narrowed(x: Any?, flag: Boolean) = if (flag || x is String) pick(x, "fixed") else false
            fun spread(x: Any?, flag: Boolean) = if (flag || x is String) pick(x, *arrayOf("fixed")) else false
            fun widened(x: Any?, flag: Boolean) = if (flag || x is String) pick(x as Any?, "fixed") else true
        """.trimIndent()
        val catalog = File(dir, "sites.tsv")
        val original = compile(source, enabled = false)
        val measured = compile(source, catalog)
        val edited = compile(source.replace("||", "&&"), enabled = false)
        val affected = listOf("narrowed", "spread")
        for (name in affected) {
            assertEquals(false, original.call(name, "text", true))
            assertEquals(false, measured.call(name, "text", true))
            assertEquals(true, edited.call(name, "text", true))
        }
        assertEquals(affected.map { source.position("fun $it", "||") }, skipped("ReplaceLogical"))
        val kept = MutantCatalog.read(catalog).single { it.operator == "ReplaceLogical" }
        assertEquals(source.position("fun widened", "||"), kept.line to kept.column)
        for (value in listOf(null, 42, "text")) for (flag in listOf(false, true)) {
            activeMutant = NO_MUTANT
            assertEquals(original.call("widened", value, flag), measured.call("widened", value, flag))
            activeMutant = kept.id
            assertEquals(edited.call("widened", value, flag), measured.call("widened", value, flag))
        }
    }

    @Test
    fun newlyAvailableSmartCastsCanChangeJavaOverloadsInTheBranchAndTheRightOperand() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            import dev.mutakt.compiler.JavaStrings.checked
            import dev.mutakt.compiler.JavaStrings.serial
            import kotlin.contracts.*
            @OptIn(ExperimentalContracts::class)
            fun Any?.hasText(): Boolean { contract { returns(true) implies (this@hasText is String) }; return this is String }
            fun Any?.pick() = false
            fun String.pick() = true
            fun choose(x: Any?) = false
            fun choose(x: String?) = true
            fun fromRight(x: Any?, f: Boolean) = if (f || x is String) enabled(x) else false
            fun fromLeft(x: Any?, f: Boolean) = if (x is String || f) enabled(x) else false
            fun rightOperand(x: Any?, f: Boolean) = x is String || enabled(x)
            fun elseBranch(x: Any?, f: Boolean) = if (f && x !is String) false else enabled(x)
            fun continuation(x: Any?, f: Boolean): Boolean { if (f && x !is String) return false; return enabled(x) }
            fun inverseRhs(x: Any?, f: Boolean) = x !is String && enabled(x)
            fun notNullOverload(x: String?, f: Boolean) = if (f || x!!.isNotEmpty()) checked(x) else false
            fun booleanAlias(x: Any?, f: Boolean): Boolean { val text = x is String; return if (f || text) enabled(x) else false }
            fun valueAlias(x: Any?, f: Boolean): Boolean { val key = x; return if (f || key is String) enabled(x) else false }
            class Box(val key: Any?)
            fun member(x: Any?, f: Boolean): Boolean { val b = Box(x); return if (f || b.key is String) enabled(b.key) else false }
            fun whenBranch(x: Any?, f: Boolean) = when { f || x is String -> enabled(x); else -> false }
            fun intersect(x: CharSequence, f: Boolean) = if (f || x is java.io.Serializable) serial(x) else false
            fun receiverContract(x: Any?, f: Boolean) = if (f || x.hasText()) enabled(x) else false
            fun extensionOverload(x: Any?, f: Boolean) = if (f || x is String) x.pick() else false
            fun stdlibContract(x: String?, f: Boolean) = if (f || !x.isNullOrEmpty()) checked(x) else false
            fun knownNull(x: Any?, f: Boolean) = if (f || x == null) choose(x) else false
            fun afterConditionContract(x: Any?, f: Boolean): Boolean { require(f || x is String); return enabled(x) }
            fun contractInBranch(x: Any?, f: Boolean) = if (f) { require(f || x is String); enabled(x) } else false
            fun elvisArgument(x: Any?, f: Boolean) = if (f || x is String) enabled(x ?: "") else false
            fun tryArgument(x: Any?, f: Boolean) = if (f || x is String) enabled(try { x } catch (_: IllegalStateException) { "" }) else false
            fun catchArgument(x: Any?, f: Boolean) = if (f || x is String) enabled(try { error("catch") } catch (_: IllegalStateException) { x }) else false
            fun inferredElvisLocal(x: Any?, f: Boolean): Boolean { return if (f || x is String) { val value = x ?: ""; enabled(value) } else false }
            fun inferredElvisVar(x: Any?, f: Boolean): Boolean { return if (f || x is String) { var value = x ?: ""; enabled(value) } else false }
            fun platformOverload(x: String?, f: Boolean) = if (f || x!!.isNotEmpty()) enabled(x) else false
            fun widenedType(x: Any?, f: Boolean) = if (f || x is String) enabled(x as Any?) else true
            fun widenedRhs(x: Any?, f: Boolean) = x is String || enabled(x as Any?)
            fun widenedNullable(x: String?, f: Boolean) = if (f || x!!.isNotEmpty()) checked(x as Any?) else true
            fun widenedElse(x: Any?, f: Boolean) = if (f && x !is String) true else enabled(x as Any?)
            fun widenedAlias(x: Any?, f: Boolean): Boolean { val text = x is String; return if (f || text) enabled(x as Any?) else true }
            fun widenedIntersection(x: CharSequence, f: Boolean) = if (f || x is java.io.Serializable) serial(x as Any?) else true
            fun widenedNullFact(x: Any?, f: Boolean) = if (f || x == null) choose(x as Any?) else true
            fun widenedContract(x: Any?, f: Boolean): Boolean { require(f || x is String); return enabled(x as Any?) }
            fun widenedContractInBranch(x: Any?, f: Boolean) = if (f) { require(f || x is String); enabled(x as Any?) } else false
            fun widenedElvis(x: Any?, f: Boolean) = if (f || x is String) enabled((x ?: "") as Any?) else true
            fun widenedTry(x: Any?, f: Boolean) = if (f || x is String) enabled(try { x as Any? } catch (_: IllegalStateException) { "" }) else false
            fun nullableElvisLocal(x: Any?, f: Boolean): Boolean { return if (f || x is String) { val value: Any? = x ?: ""; enabled(value) } else true }
            fun nonNullElvisLocal(x: Any?, f: Boolean): Boolean { return if (f || x is String) { val value: Any = x ?: ""; enabled(value) } else true }
            fun widenedElvisRead(x: Any?, f: Boolean): Boolean { return if (f || x is String) { val value = x ?: ""; enabled(value as Any?) } else true }
            fun nullableElvisVar(x: Any?, f: Boolean): Boolean { return if (f || x is String) { var value: Any? = x ?: ""; enabled(value) } else true }
            fun nonNullElvisVar(x: Any?, f: Boolean): Boolean { return if (f || x is String) { var value: Any = x ?: ""; enabled(value) } else true }
            fun widenedElvisVarRead(x: Any?, f: Boolean): Boolean { return if (f || x is String) { var value = x ?: ""; enabled(value as Any?) } else true }
        """.trimIndent()
        val catalog = File(dir, "sites.tsv")
        val original = compile(source, enabled = false)
        val instrumented = compile(source, catalog)
        val edited = compile(source.lines().joinToString("\n") {
            if ("||" in it) it.replace("||", "&&") else it.replace("&&", "||")
        }, enabled = false)
        val narrowedBranches = listOf("fromRight", "fromLeft", "notNullOverload", "booleanAlias", "valueAlias", "member", "whenBranch",
            "intersect", "receiverContract", "extensionOverload", "stdlibContract", "afterConditionContract", "contractInBranch",
            "elvisArgument", "tryArgument", "catchArgument", "inferredElvisLocal", "inferredElvisVar")
        for (name in narrowedBranches) {
            assertEquals(false, original.outcome(name, "x", true), name)
            assertEquals(false, instrumented.outcome(name, "x", true), name)
            assertEquals(true, edited.outcome(name, "x", true), name)
        }
        assertEquals(false, original.outcome("knownNull", null, true))
        assertEquals(false, instrumented.outcome("knownNull", null, true))
        assertEquals(true, edited.outcome("knownNull", null, true))
        for (name in listOf("rightOperand", "platformOverload")) {
            assertEquals(true, original.outcome(name, "x", true), name)
            assertEquals(true, instrumented.outcome(name, "x", true), name)
            assertEquals(true, edited.outcome(name, "x", true), name)
        }
        for (name in listOf("elseBranch", "continuation", "inverseRhs")) {
            assertEquals(false, original.outcome(name, "x", false), name)
            assertEquals(false, instrumented.outcome(name, "x", false), name)
            assertEquals(true, edited.outcome(name, "x", false), name)
        }
        val rows = MutantCatalog.read(catalog).filter { it.operator == "ReplaceLogical" }.associateBy { it.line to it.column }
        val exclusions = skipped("ReplaceLogical")
        val affected = ((narrowedBranches + listOf("rightOperand", "knownNull")).map { source.position("fun $it(", "||") } +
            listOf("elseBranch", "continuation", "inverseRhs").map { source.position("fun $it(", "&&") }).sortedBy { it.first }
        assertEquals(emptySet<Pair<Int, Int>>(), rows.keys.intersect(affected.toSet()))
        assertEquals(affected, exclusions.filter { it in affected })

        val inputs = listOf(null, "", "x")
        val healthy = listOf("widenedType", "widenedRhs", "widenedNullable", "widenedElse", "widenedAlias", "widenedIntersection", "widenedNullFact",
            "widenedContract", "widenedContractInBranch", "widenedElvis", "widenedTry", "nullableElvisLocal", "nonNullElvisLocal", "widenedElvisRead",
            "nullableElvisVar", "nonNullElvisVar", "widenedElvisVarRead")
        // The unannotated Java overload already accepts String?. Only the explicit widenings
        // guarantee that recompiling the edit must use Object regardless of available overloads.
        val platform = source.position("fun platformOverload(", "||")
        assertEquals(1, listOf(platform in rows, platform in exclusions).count { it })
        for (name in healthy + listOfNotNull("platformOverload".takeIf { platform in rows })) {
            val position = source.position("fun $name(", if (name == "widenedElse") "&&" else "||")
            val id = rows.getValue(position).id
            val observations = when (name) {
                "widenedNullable", "platformOverload" -> inputs
                "widenedIntersection" -> listOf(java.nio.CharBuffer.wrap("buffer"), "", "x")
                else -> inputs + 42
            }
            fun probe(loader: ClassLoader) = observations.flatMap { x -> listOf(true, false).map { flag -> loader.outcome(name, x, flag) } }
            activeMutant = NO_MUTANT
            assertEquals(probe(original), probe(instrumented), name)
            activeMutant = id
            assertEquals(probe(edited), probe(instrumented), name)
        }
    }

    @Test
    fun booleanEditsCanIntroduceNarrowingFromTypePredicatesAndContracts() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            import kotlin.contracts.*
            @OptIn(ExperimentalContracts::class)
            fun isText(x: Any?): Boolean { contract { returns(true) implies (x is String) }; return x is String }
            @OptIn(ExperimentalContracts::class)
            fun findText(x: Any?): String? { contract { returnsNotNull() implies (x is String) }; return x as? String }
            @OptIn(ExperimentalContracts::class)
            fun nullForText(x: Any?): String? { contract { returns(null) implies (x is String) }; return if (x is String) null else "other" }
            @OptIn(ExperimentalContracts::class)
            fun requireText(x: Any?): Boolean { contract { returnsNotNull() implies (x is String) }; require(x is String); return true }
            fun findOrdinary(x: Any?) = x as? String
            fun looksLikeText(x: Any?): Boolean = x is String
            fun unaryType(x: Any?, f: Boolean) = if (!(x is String)) enabled(x) else false
            fun unaryContract(x: Any?, f: Boolean) = if (!isText(x)) enabled(x) else false
            fun equalityType(x: Any?, f: Boolean) = if ((x is String) == false) enabled(x) else false
            fun equalityContract(x: Any?, f: Boolean) = if (isText(x) == false) enabled(x) else false
            fun failedCast(x: Any?, f: Boolean) = if ((x as? String) == null) enabled(x) else false
            fun failedCall(x: Any?, f: Boolean) = if ((x as? String)?.length != 1) enabled(x) else false
            fun failedFloat(x: Any?, f: Boolean) = if ((x as? String)?.length?.toFloat() != 1f) enabled(x) else false
            fun unrelatedCall(x: Any?, f: Boolean) = if ((x as? String)?.length != 1) enabled(x as Any?) else true
            fun logicalContract(x: Any?, f: Boolean) = if (f || isText(x)) enabled(x) else false
            fun nonNullResult(x: Any?, f: Boolean) = if (f || findText(x) != null) enabled(x) else false
            fun nullResult(x: Any?, f: Boolean) = if (f || nullForText(x) == null) enabled(x) else false
            fun definiteResult(x: Any?, f: Boolean) = if (f || requireText(x)) enabled(x) else false
            fun widened(x: Any?, f: Boolean) = if (!isText(x)) enabled(x as Any?) else true
            fun ordinary(x: Any?, f: Boolean) = if (f || looksLikeText(x)) enabled(x) else true
            fun ordinaryResult(x: Any?, f: Boolean) = if (f || findOrdinary(x) != null) enabled(x) else true
        """.trimIndent()
        val catalog = File(dir, "sites.tsv")
        val original = compile(source, enabled = false)
        val instrumented = compile(source, catalog)
        val hand = compile(source.replace("if (!", "if (").replace(" == false", " != false").replace(" || ", " && ")
            .replace("String) == null", "String) != null").replace(" != 1", " == 1"), enabled = false)
        val mutants = MutantCatalog.read(catalog)
        val operators = listOf(
            Triple("RemoveBooleanNegation", "!", listOf("unaryType", "unaryContract")),
            Triple("NegateEquality", "==", listOf("equalityType", "equalityContract", "failedCast")),
            Triple("NegateEquality", "!=", listOf("failedCall", "failedFloat")),
            Triple("ReplaceLogical", "||", listOf("logicalContract", "nonNullResult", "nullResult", "definiteResult")),
        )
        for ((operator, token, functions) in operators) {
            for (name in functions) {
                assertEquals(false, original.outcome(name, "x", true), name)
                assertEquals(false, instrumented.outcome(name, "x", true), name)
                assertEquals(true, hand.outcome(name, "x", true), name)
            }
            val expected = functions.map { source.position("fun $it(", token) }
            assertEquals(emptySet<Pair<Int, Int>>(), mutants.filter { it.operator == operator }.map { it.line to it.column }.intersect(expected.toSet()), operator)
            assertEquals(expected, skipped(operator).filter { it in expected }, operator)
        }
        for ((name, operator, token) in listOf(
            Triple("widened", "RemoveBooleanNegation", "!"),
            Triple("unrelatedCall", "NegateEquality", "!="),
            Triple("ordinary", "ReplaceLogical", "||"),
            Triple("ordinaryResult", "ReplaceLogical", "||"),
        )) {
            val position = source.position("fun $name(", token)
            val mutant = mutants.single { it.operator == operator && (it.line to it.column) == position }
            fun results(loader: ClassLoader) = listOf(null, 42, "x").flatMap { x -> listOf(true, false).map { loader.outcome(name, x, it) } }
            activeMutant = NO_MUTANT
            assertEquals(results(original), results(instrumented), name)
            activeMutant = mutant.id
            assertEquals(results(hand), results(instrumented), name)
        }
    }

    @Test
    fun compoundContractOnlyExcludesALogicalEditWhenItChangesOverloadResolution() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            import kotlin.contracts.*
            @Suppress("mutakt") @OptIn(ExperimentalContracts::class)
            fun both(value: Any?, permit: Boolean): Boolean {
                contract { returns(true) implies (value is String && permit) }
                return value is String && permit
            }
            @Suppress("mutakt") @OptIn(ExperimentalContracts::class)
            fun either(value: Any?, permit: Boolean): Boolean {
                contract { returns(true) implies (value is String || permit) }
                return value is String || permit
            }
            fun byBoth(value: Any?, gate: Boolean, permit: Boolean) = if (gate || both(value, permit)) enabled(value) else true
            fun byEither(value: Any?, gate: Boolean, permit: Boolean) = if (gate || either(value, permit)) enabled(value) else true
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val original = compile(source, enabled = false)
        val instrumented = compile(source, catalog)
        val editedBoth = compile(source.replace("gate || both", "gate && both"), enabled = false)
        val editedEither = compile(source.replace("gate || either", "gate && either"), enabled = false)

        assertEquals(false, original.call("byBoth", "text", true, true))
        assertEquals(false, instrumented.call("byBoth", "text", true, true))
        assertEquals(true, editedBoth.call("byBoth", "text", true, true))

        val bothSite = source.position("fun byBoth", "||")
        val eitherSite = source.position("fun byEither", "||")
        val logical = MutantCatalog.read(catalog).filter { it.operator == "ReplaceLogical" }
        assertEquals(listOf(eitherSite), logical.map { it.line to it.column })
        assertEquals(listOf(bothSite), skipped("ReplaceLogical"))

        fun eitherResults(loader: ClassLoader) = listOf(null, 42, "text").flatMap { value ->
            listOf(false, true).flatMap { gate ->
                listOf(false, true).map { permit -> loader.call("byEither", value, gate, permit) }
            }
        }
        assertEquals(eitherResults(original), eitherResults(instrumented))
        assertEquals(false, original.call("byEither", null, false, true))
        assertEquals(true, editedEither.call("byEither", null, false, true))
        activeMutant = logical.single().id
        assertEquals(eitherResults(editedEither), eitherResults(instrumented))
    }

    @Test
    fun aReifiedContractUsesTheTypeArgumentOfTheCheckedValue() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            import kotlin.contracts.*
            @Suppress("mutakt") @OptIn(ExperimentalContracts::class)
            inline fun <reified K, reified V> entryMatches(key: Any?, value: Any?): Boolean {
                contract { returns(true) implies (value is V) }
                return key is K && value is V
            }
            fun stringValue(value: Any?, gate: Boolean) = if (gate || entryMatches<Any?, String>("key", value)) enabled(value) else true
            fun anyValue(value: Any?, gate: Boolean) = if (gate || entryMatches<String, Any?>("key", value)) enabled(value) else true
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val original = compile(source, enabled = false)
        val instrumented = compile(source, catalog)
        fun handEdit(types: String) = compile(source.replace("|| entryMatches<$types>", "&& entryMatches<$types>"), enabled = false)
        val editedString = handEdit("Any?, String")
        val editedAny = handEdit("String, Any?")

        // A String key leaves the overload for value alone; a String value selects enabled(String).
        assertEquals(false, original.call("stringValue", "text", true))
        assertEquals(false, instrumented.call("stringValue", "text", true))
        assertEquals(true, editedString.call("stringValue", "text", true))
        val logical = MutantCatalog.read(catalog).filter { it.operator == "ReplaceLogical" }
        assertEquals(listOf(source.position("fun anyValue(", "||")), logical.map { it.line to it.column })
        assertEquals(listOf(source.position("fun stringValue(", "||")), skipped("ReplaceLogical"))

        fun outcomes(loader: ClassLoader) = listOf(null, "text", 42).flatMap { value ->
            listOf(false, true).map { gate -> loader.call("anyValue", value, gate) }
        }
        assertEquals(outcomes(original), outcomes(instrumented))
        assertEquals(false, original.call("anyValue", null, false))
        assertEquals(true, editedAny.call("anyValue", null, false))
        activeMutant = logical.single().id
        assertEquals(outcomes(editedAny), outcomes(instrumented))
    }

    @Test
    fun aContractInsideAFieldOrInitializerProtectsTheDependentOverload() {
        val source = """
            import kotlin.contracts.*
            import dev.mutakt.compiler.JavaStrings.enabled
            @OptIn(ExperimentalContracts::class)
            fun text(x: Any?): Boolean { contract { returns(true) implies (x is String) }; return x is String }
            class Field(x: Any?, f: Boolean) { val selected = if (text(x) && f) enabled(x) else false }
            class Init(x: Any?, f: Boolean) {
                val selected: Boolean
                init { selected = if (text(x) && f) enabled(x) else false }
            }
            @Suppress("mutakt") fun field(x: Any?, f: Boolean) = Field(x, f).selected
            @Suppress("mutakt") fun init(x: Any?, f: Boolean) = Init(x, f).selected
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val original = compile(source, enabled = false)
        val edited = compile(source.replace("&&", "||"), enabled = false)
        val instrumented = compile(source, catalog)
        for (name in listOf("field", "init")) {
            assertEquals(true, original.call(name, "x", true))
            assertEquals(false, edited.call(name, "x", true))
            for (x in listOf("x", 1, null)) for (flag in listOf(true, false)) {
                assertEquals(original.call(name, x, flag), instrumented.call(name, x, flag))
            }
        }
        assertEquals(listOf(source.position("class Field", "&&"), source.position("init {", "&&")), skipped("ReplaceLogical"))
        assertEquals(emptyList<Int>(), MutantCatalog.read(catalog).filter { it.operator == "ReplaceLogical" }.map { it.line })
    }

    @Test
    fun aGuardKeepsItsSmartCastWhenAnIndependentStringComparisonIsEdited() {
        val guards = linkedMapOf(
            "early" to "if (x !is String) return false",
            "explicit" to "if (x is String) Unit else return false",
            "negated" to "if (!(x is String)) return false",
            "compared" to "if ((x is String) == false) return false",
            "left" to "if (x !is String || stop) return false",
            "right" to "if (stop || x !is String) return false",
        )
        val source = "import dev.mutakt.compiler.JavaStrings.enabled\n" + guards.entries.joinToString("\n") { (name, guard) ->
            "fun $name(x: Any?, f: Boolean, stop: Boolean): Boolean { $guard; return if (f && x == \"key\") enabled(x) else false }"
        }
        val catalog = File(dir, "mutants.tsv")
        val original = compile(source, enabled = false)
        val edited = compile(source.replace("&&", "||"), enabled = false)
        val instrumented = compile(source, catalog)
        val sites = MutantCatalog.read(catalog).filter { it.operator == "ReplaceLogical" }.associateBy { it.line to it.column }
        assertEquals(guards.keys.map { source.position("fun $it(", "&&") }.toSet(), sites.keys)
        for (name in guards.keys) {
            assertEquals(false, original.call(name, "key", false, false))
            assertEquals(true, edited.call(name, "key", false, false))
            val id = sites.getValue(source.position("fun $name(", "&&")).id
            for (x in listOf("key", "other", 1, null)) for (f in listOf(true, false)) for (stop in listOf(true, false)) {
                activeMutant = NO_MUTANT
                assertEquals(original.call(name, x, f, stop), instrumented.call(name, x, f, stop), name)
                activeMutant = id
                assertEquals(edited.call(name, x, f, stop), instrumented.call(name, x, f, stop), name)
            }
        }
    }

    @Test
    fun aNonNullInputCanGainANarrowerTypeWithoutGainingANullCheck() {
        val source = """
            import dev.mutakt.compiler.JavaStrings.enabled
            fun direct(x: Any, f: Boolean, b: Boolean) = if (f || x is String) enabled(x) else b
            fun widened(x: Any, f: Boolean, b: Boolean) = if (f || x is String) enabled(x as Any) else b
        """.trimIndent()
        checkCompoundSelections(
            source, affected = listOf("direct"), stable = listOf("widened"),
            distinguishingInput = "x", otherInputs = listOf(3), originalResult = false, narrowedResult = true,
        )
    }

    @Test
    fun classInitializersAndFollowingFieldsPreserveEachSeparatelyCompiledSourceEdit() {
        val source = """
            import java.util.Objects
            import kotlin.contracts.*
            import dev.mutakt.compiler.JavaStrings
            @OptIn(ExperimentalContracts::class)
            fun requireKey(key: String?) { contract { returns() implies (key != null) }; Objects.requireNonNull(key, "explicit") }
            class Holder(key: String?) { init { requireKey(key) }; val hash = key.hashCode() }
            class Logical(key: Any?, flag: Boolean) { init { if (key !is String || flag) error("bad") }; val on = JavaStrings.enabled(key) }
            @Suppress("mutakt") fun holder(key: String?) = Holder(key).hash
            @Suppress("mutakt") fun logical(key: Any?) = Logical(key, false).on
        """.trimIndent()
        val plain = compile(source, enabled = false)
        val catalog = File(dir, "mutants.tsv")
        val instrumented = compile(source, catalog)
        val mutants = MutantCatalog.read(catalog)
        fun select(operator: String, position: Pair<Int, Int>) {
            activeMutant = mutants.single { it.operator == operator && it.line == position.first && it.column == position.second }.id
        }

        assertEquals(Thrown(NullPointerException::class.java, "explicit"), plain.outcome("holder", null))
        assertEquals(plain.outcome("holder", null), instrumented.outcome("holder", null))
        assertEquals(Thrown(IllegalStateException::class.java, "bad"), plain.outcome("logical", 42))
        assertEquals(plain.outcome("logical", 42), instrumented.outcome("logical", 42))

        val removed = compile(source.replace("init { requireKey(key) }", "init { Unit }"), enabled = false)
        assertEquals(0, removed.outcome("holder", null))
        select("RemoveUnitCall", source.position("class Holder", "requireKey"))
        assertEquals(removed.outcome("holder", null), instrumented.outcome("holder", null))

        val changed = compile(source.replace("key !is String || flag", "key !is String && flag"), enabled = false)
        assertEquals(false, changed.outcome("logical", 42))
        select("ReplaceLogical", source.position("class Logical", "||"))
        assertEquals(changed.outcome("logical", 42), instrumented.outcome("logical", 42))
    }

    @Test
    fun aLongChainOfIndependentTypeChecksKeepsEveryLogicalMutation() {
        val variables = (0 until 400).map { "v$it" }
        val source = buildString {
            appendLine("fun all(values: Array<Any?>): Boolean {")
            variables.forEachIndexed { index, name -> appendLine("    val $name = values[$index]") }
            appendLine("    return " + variables.joinToString(" && ") { "$it is String" })
            appendLine("}")
        }
        val catalog = File(dir, "mutants.tsv")
        val instrumented = compile(source, catalog)
        val logical = MutantCatalog.read(catalog).filter { it.operator == "ReplaceLogical" }
        assertEquals(variables.size - 1, logical.size)
        assertEquals(emptyList<Pair<Int, Int>>(), skipped("ReplaceLogical"))
        val values = Array<Any?>(variables.size) { "text" }
        assertEquals(true, instrumented.call("all", values))
        values[0] = null
        assertEquals(false, instrumented.call("all", values))
        activeMutant = logical.minBy { it.column }.id
        assertEquals(true, instrumented.call("all", values))
    }

    @Test
    fun longLogicalChainsWithNarrowingInTheSameMethodKeepTheirIndependentOperators() {
        val size = 400
        val values = (0 until size).map { "a[$it]" }
        val and = values.joinToString(" && ")
        val or = values.joinToString(" || ")
        val source = """
            fun all(a: BooleanArray, key: String?): Boolean {
                val result = $and
                return if (key != null && key.hashCode() == 0) false else result
            }
            fun any(a: BooleanArray, key: String?): Boolean {
                val result = $or
                return if (key != null && key.hashCode() == 0) false else result
            }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val plain = compile(source, enabled = false)
        val instrumented = compile(source, catalog)
        val edited = compile(source.replace(and, "(a[0] || a[1]) && " + values.drop(2).joinToString(" && "))
            .replace(or, "(a[0] && a[1]) || " + values.drop(2).joinToString(" || ")), enabled = false)
        val mutants = MutantCatalog.read(catalog)
        val guards = source.lines().withIndex().filter { "key != null &&" in it.value }
            .map { (line, text) -> line + 1 to text.indexOf("&&") + 1 }
        assertEquals(guards, skipped("ReplaceLogical"))
        for ((name, expression, input) in listOf(
            Triple("all", and, BooleanArray(size) { it != 0 }), Triple("any", or, BooleanArray(size) { it == 0 }),
        )) {
            val operator = if (name == "all") "&&" else "||"
            val first = source.position(expression, operator)
            val id = mutants.single { it.operator == "ReplaceLogical" && it.line == first.first && it.column == first.second }.id
            activeMutant = NO_MUTANT
            assertEquals(name == "any", plain.call(name, input, null))
            assertEquals(plain.call(name, input, null), instrumented.call(name, input, null))
            activeMutant = id
            assertEquals(name == "all", edited.call(name, input, null))
            assertEquals(edited.call(name, input, null), instrumented.call(name, input, null))
        }
    }

    @Test
    fun includesTheFirstReadWhenAConditionalArgumentStartsAtThatPosition() {
        val source = """
            @Suppress("mutakt", "UNUSED_PARAMETER") fun take(value: Any?) = Unit
            fun first(x: Any?, flag: Boolean) { take(if (flag) x else null) }
        """.trimIndent()
        val catalog = File(dir, "sites.tsv")
        compile(source, catalog)
        val site = MutantCatalog.read(catalog).single()
        assertEquals("RemoveUnitCall", site.operator)
        assertEquals(source.position("fun first(", "take("), site.line to site.column)
    }

    @Test
    fun anExternalContractCanProveNonNullEvenWhenItsClassIsOnlyPresentAtRuntime() {
        fun classes(loader: ClassLoader) = (loader as URLClassLoader).use { File(it.urLs.single().toURI()) }
        val model = classes(compile("package model; interface Tag", enabled = false))
        val guards = """
            @file:OptIn(kotlin.contracts.ExperimentalContracts::class)
            package guards
            import model.Tag
            import kotlin.contracts.*
            fun tagged(): Any? = object : Tag {}
            fun isTagged(x: Any?): Boolean {
                contract { returns(true) implies (x is Tag) }
                return x is Tag
            }
            fun isOther(x: Any?): Boolean {
                contract { returns(true) implies (x !is Tag?) }
                return x !is Tag?
            }
        """.trimIndent()
        val library = classes(compile(guards, enabled = false, additionalClasspath = listOf(model)))
        val source = """
            import guards.*
            @JvmName("nullable") fun enabled(x: Any?) = false
            fun enabled(x: Any) = true
            fun positive(x: Any?, flag: Boolean) = if (flag || isTagged(x)) enabled(x) else false
            fun negative(x: Any?, flag: Boolean) = if (flag || isOther(x)) enabled(x) else false
            fun example() = positive(tagged(), true)
            fun other() = negative("string", true)
            fun unrelated(x: Any?, y: Any?, flag: Boolean) = if (flag || isTagged(x)) enabled(y) else false
        """.trimIndent()
        fun consumer(text: String, catalog: File? = null): URLClassLoader {
            val loader = compile(text, catalog, enabled = catalog != null, additionalClasspath = listOf(library)) as URLClassLoader
            return loader.use {
                URLClassLoader(it.urLs + library.toURI().toURL() + model.toURI().toURL(), it.parent)
            }
        }
        val catalog = File(dir, "sites.tsv")
        consumer(source).use { original ->
            consumer(source.replace("||", "&&")).use { edited ->
                consumer(source, catalog).use { instrumented ->
                    for (name in listOf("example", "other")) {
                        assertEquals(false, original.call(name), name)
                        assertEquals(false, instrumented.call(name), name)
                        assertEquals(true, edited.call(name), name)
                    }
                }
            }
        }
        val sites = MutantCatalog.read(catalog).filter { it.operator == "ReplaceLogical" }
        assertEquals(listOf(source.position("fun unrelated", "||")), sites.map { it.line to it.column })
        assertEquals(listOf("positive", "negative").map { source.position("fun $it", "||") }, skipped("ReplaceLogical"))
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
