package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class SmartCastGuardTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    @Test
    fun `only an argument evaluated after a guard can change overload when the guard is edited`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val loader = compile("""
            import dev.mutakt.compiler.JavaStrings.enabled
            fun before(x: Any, flag: Boolean, other: Any?): Boolean {
                val accepted = enabled(x)
                return if (flag || x is String) enabled(other) else !accepted
            }
            fun inside(x: Any, flag: Boolean) = if (flag || x is String) enabled(x) else true
        """.trimIndent(), catalog)
        // Narrowing x cannot affect a prior call or the overload chosen for an unrelated argument.
        val edit = MutantCatalog.read(catalog).single { it.operator == "ReplaceLogical" }
        assertEquals(4, edit.line)
        assertEquals(false, loader.call("before", "ticket", false, "other"))
        assertEquals(false, loader.call("inside", "ticket", false))
        activeMutant = edit.id
        assertEquals(true, loader.call("before", "ticket", false, "other"))
        assertEquals(false, loader.call("inside", "ticket", false))
    }

    @Test
    fun aLiteralTrueInAMultiBranchWhenIsNotAnElseGuard(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val loader = compile("""
            interface Item { fun amount(): Int }
            interface Ticket : Item
            class Pass : Ticket { override fun amount() = 6 }
            private var hits = ""
            @Suppress("mutakt") fun note(label: String) { hits += label }
            fun multi(x: Any?, allow: Boolean) {
                when { x !is Item -> return; true -> note("A"); else -> note("B") }
                if (x is Ticket || allow) note("C")
                note(x.amount().toString())
            }
            fun simple(x: Any?, allow: Boolean) {
                if (x !is Item) return
                if (x is Ticket || allow) note("D")
                note(x.amount().toString())
            }
            @Suppress("mutakt") fun observe(): String {
                hits = ""
                multi(Pass(), false)
                simple(Pass(), false)
                return hits
            }
        """.trimIndent(), catalog)
        val editable = MutantCatalog.read(catalog).single { it.operator == "ReplaceLogical" }
        assertEquals(13, editable.line)
        assertEquals("AC6D6", loader.call("observe"))
        activeMutant = editable.id
        assertEquals("AC66", loader.call("observe"))
    }

    @Test
    fun aContractOnANonNullableValueProtectsTheTypeCheck(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val loader = compile("""
            @file:OptIn(kotlin.contracts.ExperimentalContracts::class)
            import kotlin.contracts.*
            @Suppress("mutakt") fun text(value: Any): Boolean {
                contract { returns(true) implies (value is String) }
                return value is String
            }
            fun length(value: Any): Int {
                if (!text(value)) return 0
                return value.length
            }
            fun other(value: Any) = !text(value)
        """.trimIndent(), catalog)
        val negation = MutantCatalog.read(catalog).single { it.operator == "RemoveBooleanNegation" }
        assertEquals(11, negation.line)
        assertEquals(3, loader.call("length", "abc"))
        assertEquals(0, loader.call("length", 1))
        assertEquals(true, loader.call("other", 1))
        activeMutant = negation.id
        assertEquals(false, loader.call("other", 1))
        assertEquals(0, loader.call("length", 1))
    }

    @Test
    fun `an independent outer guard leaves the inner alternative editable`(@TempDir dir: File) {
        val source = """
            interface Item { fun amount(): Int }
            interface Ticket: Item
            class Pass: Ticket { override fun amount() = 6 }
            private var hits = ""
            @Suppress("mutakt") fun note(label: String) { hits += label }
            @Suppress("mutakt") fun consume(value: Int) {}
            fun early(x: Any?, allow: Boolean) {
                if (x !is Item) return
                if (x is Ticket || allow) note("A")
                consume(x.amount())
            }
            fun alternative(x: Any?, allow: Boolean) {
                if (x is Item) consume(0) else return
                if (x is Ticket || allow) note("B")
                consume(x.amount())
            }
            fun nullable(x: Item?, allow: Boolean) {
                if (x != null) {
                    if (x is Ticket || allow) note("C")
                    consume(x.amount())
                }
            }
            fun left(x: Any?, on: Boolean, allow: Boolean) {
                if (x is Item && on) {
                    if (x is Ticket || allow) note("D")
                    consume(x.amount())
                }
            }
            fun right(x: Any?, on: Boolean, allow: Boolean) {
                if (on && x is Item) {
                    if (x is Ticket || allow) note("E")
                    consume(x.amount())
                }
            }
            fun unrelated(a: Boolean, b: Boolean, x: Any): Boolean {
                if (a && b) note("F")
                return x is Item && x.amount() > 0
            }
            class Box(val n: Int?)
            @Suppress("mutakt") fun make() = Box(null)
            fun calls(allow: Boolean) {
                if (make().n != null || allow) note("G")
                consume(make().n ?: 0)
            }
            @Suppress("mutakt") fun observe(): String {
                hits = ""
                val pass = Pass()
                early(pass, false)
                alternative(pass, false)
                nullable(pass, false)
                left(pass, true, false)
                right(pass, true, false)
                unrelated(true, false, pass)
                calls(true)
                return hits
            }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val alternatives = MutantCatalog.read(catalog).filter { it.operator == "ReplaceLogical" }.sortedBy { it.line }
        assertEquals("ABCDEG", loader.call("observe"))
        val expected = listOf("BCDEG", "ACDEG", "ABDEG", "ABCEG", "ABCDG", "ABCDEFG", "ABCDE")
        assertEquals(expected.size, alternatives.size)
        for ((i, site) in alternatives.withIndex()) {
            activeMutant = site.id
            assertEquals(expected[i], loader.call("observe"), "line ${site.line}")
        }
    }

    @Test
    fun `conditions that supply the required type or null check cannot be flipped`(@TempDir dir: File) {
        val source = """
            @Suppress("mutakt") fun ready() = true
            @Suppress("mutakt") fun visit() {}
            fun direct(x: Any?) = x is String && x.isNotEmpty()
            fun nested(x: Any?, enabled: Boolean): Int {
                if (x != null) { if (x is String && enabled) return x.length }
                return 0
            }
            fun record(x: Any?) {
                if (x is String && x.isNotEmpty()) visit()
                if (ready()) visit()
            }
            fun valid(s: String?) = !s.isNullOrEmpty() && s.length > 3
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val lines = source.lines().mapIndexedNotNull { i, line -> (i + 1).takeIf { "&&" in line } }
        assertEquals(emptyList<Int>(), MutantCatalog.read(catalog).filter { it.operator == "ReplaceLogical" }.map { it.line })
        val skipped = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }
            .filter { it[0] == "smart_cast_skipped" && it[3] == "ReplaceLogical" }.map { it[2].toInt() }
        assertEquals(lines, skipped.sorted())
        assertEquals(false, loader.call("direct", 42))
        assertEquals(0, loader.call("nested", 42, true))
        assertEquals(3, loader.call("nested", "cat", true))
        loader.call("record", null)
        assertEquals(false, loader.call("valid", null))
        assertEquals(true, loader.call("valid", "abcd"))
    }

    @Test
    fun `comparisons distinguish a smart cast from a separate type test or a nested safe cast`(@TempDir dir: File) {
        val source = """
            var visits = 0
            @Suppress("mutakt") fun visit(value: Any?) { visits++ }
            fun check(x: Any?): Boolean {
                if (x == null) visit("missing")
                return x is String
            }
            fun label(n: Int?) = if (n != null) "count=${'$'}n" else "none"
            fun valid(s: String?) = if (s.isNullOrEmpty() == false) s.length else 0
            fun cast(x: Any) = if ((x as? String) != null) x.length else 0
            fun size(s: String?) = if (s?.length == 3) s.length else 0
            class Box(val item: Any?, val amount: Int)
            fun nested(box: Box?): Boolean {
                if (box != null) visit(box.amount)
                return (box?.item as? Box)?.amount == 3
            }
            @Suppress("mutakt") fun sample() = nested(Box(Box(null, 3), 1))
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val comparisons = MutantCatalog.read(catalog).filter { it.operator == "NegateEquality" }.sortedBy { it.line }
        assertEquals(listOf(4, 14), comparisons.map { it.line })
        val skipped = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }
            .filter { it[0] == "smart_cast_skipped" && it[3] == "NegateEquality" }.map { it[2].toInt() }
        assertEquals(listOf(7, 8, 9, 10, 13), skipped.sorted())
        assertEquals(false, loader.call("check", null))
        assertEquals(1, loader.call("getVisits"))
        activeMutant = comparisons.first().id
        assertEquals(false, loader.call("check", null))
        assertEquals(1, loader.call("getVisits"))
        activeMutant = NO_MUTANT
        assertEquals("none", loader.call("label", null))
        assertEquals(0, loader.call("valid", null))
        assertEquals(0, loader.call("cast", 42))
        assertEquals(0, loader.call("size", null))
        assertEquals(true, loader.call("sample"))
        activeMutant = comparisons.last().id
        assertEquals(false, loader.call("sample"))
    }

    @Test
    fun `an earlier smart cast affects later comparisons on the same value but not a fresh call`(@TempDir dir: File) {
        val source = """
            class Box(val n: Int?)
            private var calls = 0
            @Suppress("mutakt") fun make() = Box(null)
            @Suppress("mutakt") fun visit(value: Any?) { calls++ }
            fun fresh(allow: Boolean) {
                if (make().n != null || allow) visit(make().n)
            }
            fun length(x: Any, enabled: Boolean): Int {
                if (x is String && enabled) return x.length
                return 0
            }
            fun valid(s: String?): Boolean {
                if (s != null) visit(s.length)
                return s.isNullOrEmpty() == false
            }
            fun cast(x: Any): Boolean {
                if (x is String) visit(x.length)
                return (x as? String) != null
            }
            fun size(s: String?): Boolean {
                if (s != null) visit(s.length)
                return s?.length == 3
            }
            @Suppress("mutakt") fun observe(): Int {
                calls = 0
                fresh(true)
                return calls
            }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val sites = MutantCatalog.read(catalog)
        val logical = sites.single { it.operator == "ReplaceLogical" }
        assertEquals(6, logical.line)
        assertEquals(listOf(6), sites.filter { it.operator == "NegateEquality" }.map { it.line })
        val skipped = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }
            .filter { it[0] == "smart_cast_skipped" && it[3] == "NegateEquality" }
        assertEquals(listOf(13, 14, 18, 21, 22), skipped.map { it[2].toInt() }.sorted())
        assertEquals(3, loader.call("length", "abc", true))
        assertEquals(true, loader.call("valid", "abc"))
        assertEquals(false, loader.call("cast", 42))
        assertEquals(false, loader.call("size", null))
        assertEquals(1, loader.call("observe"))
        activeMutant = logical.id
        assertEquals(0, loader.call("observe"))
    }
}
