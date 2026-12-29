package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class DispatchCandidateTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    @Test
    fun aMemberGuardOnTheSubjectIsNotAnotherEnumKey(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val loader = compile("""
            enum class Tag { A, B, C; @Suppress("mutakt") fun ready() = this == B }
            fun pick(value: Tag, key: Tag) = when (val s = value) {
                key -> "match"
                else if s.ready() -> "ready"
                else -> "other"
            }
            @Suppress("mutakt") fun observe() = Tag.entries.map { pick(it, Tag.A) }
        """.trimIndent(), catalog)
        val key = MutantCatalog.read(catalog).single { it.operator == "NegateEquality" }
        assertEquals(3, key.line)
        assertEquals(listOf("match", "ready", "other"), loader.call("observe"))
        activeMutant = key.id
        assertEquals(listOf("other", "match", "match"), loader.call("observe"))
    }

    @Test
    fun `range and literal keys in either order keep the first matching branch`(@TempDir dir: File) {
        // The later literals alone qualify for a switch. The mixed group must still take precedence.
        val source = """
            fun first(x: Int) = when (x) { in 1..3, 5 -> "group"; 6 -> "six"; 7 -> "seven"; else -> "other" }
            fun last(x: Int) = when (x) { 5, in 1..3 -> "group"; 6 -> "six"; 7 -> "seven"; else -> "other" }
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        for (name in listOf("first", "last")) {
            val inputs = listOf(0, 1, 3, 4, 5, 6, 7)
            assertEquals(
                listOf("other", "group", "group", "other", "group", "six", "seven"),
                inputs.map { loader.call(name, it) }, name,
            )
        }
    }

    @Test
    fun `an enum guard is editable but a comma separating membership tests is not a logical operator`(@TempDir dir: File) {
        val source = """
            enum class Plan { Free, Trial, Paid }
            fun purchase(p: Plan, a: Boolean, b: Boolean) = when (p) {
                Plan.Free -> "free"
                else if a && b -> "ok"
                else -> "other"
            }
            fun included(p: Plan, a: List<Plan>, b: List<Plan>) = when (p) {
                in a, in b -> "ok"
                Plan.Paid -> "paid"
                else -> "other"
            }
            fun excluded(p: Plan, a: List<Plan>, b: List<Plan>) = when (p) {
                !in a, !in b -> "ok"
                Plan.Paid -> "paid"
                else -> "other"
            }
            @Suppress("mutakt") fun observe() = listOf(
                purchase(Plan.Trial, true, false),
                included(Plan.Paid, emptyList(), listOf(Plan.Paid)),
                excluded(Plan.Trial, listOf(Plan.Trial), emptyList()),
            )
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val sites = MutantCatalog.read(catalog)
        val logical = sites.filter { it.operator == "ReplaceLogical" }
        assertEquals(listOf(4), logical.map { it.line })
        assertEquals(emptyList<Int>(), sites.filter { it.operator == "NegateEquality" }.map { it.line })
        assertEquals(listOf("other", "ok", "ok"), loader.call("observe"))
        activeMutant = logical.single().id
        assertEquals(listOf("ok", "ok", "ok"), loader.call("observe"))
    }

    @Test
    fun `an enum guard distinguishes a property from a call comparing the subject on the right`(@TempDir dir: File) {
        val source = """
            enum class Plan { Free, Trial, Paid }
            class Config(val mode: Plan)
            @Suppress("mutakt") fun current() = Plan.Trial
            @Suppress("mutakt") fun key() = 7
            fun less(p: Plan, a: Int, b: Int) = when (p) { Plan.Free -> "free"; else if a < b -> "ok"; else -> "other" }
            fun remote(p: Plan, n: Int) = when (p) { Plan.Free -> "free"; else if n == key() -> "ok"; else -> "other" }
            fun reverse(p: Plan) = when (val s = p) { Plan.Free -> "free"; else if current() == s -> "ok"; else -> "other" }
            fun prop(p: Plan, cfg: Config) = when (val s = p) { Plan.Free -> "free"; else if cfg.mode == s -> "ok"; else -> "other" }
            fun ordinal(n: Int) = when (n) { Plan.Free.ordinal -> "none"; 2 -> "paid"; else -> "other" }
            @Suppress("mutakt") fun observe() = listOf(
                less(Plan.Trial, 1, 2), remote(Plan.Trial, 7), reverse(Plan.Trial), prop(Plan.Paid, Config(Plan.Paid)), ordinal(2),
            )
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val equalities = MutantCatalog.read(catalog).filter { it.operator == "NegateEquality" }.sortedBy { it.line }
        assertEquals(listOf(5, 6, 7, 7, 9, 9), equalities.map { it.line })
        val original = listOf("ok", "ok", "ok", "ok", "paid")
        assertEquals(original, loader.call("observe"))
        val edits = listOf(0 to "free", 1 to "other", 2 to "free", 2 to "other", 4 to "none", 4 to "other")
        for ((site, edit) in equalities.zip(edits)) {
            activeMutant = site.id
            assertEquals(original.toMutableList().apply { set(edit.first, edit.second) }, loader.call("observe"))
        }
    }

    @Test
    fun `nested enum comparisons retain their exclusion reasons inside a guard and either side of a logical expression`(@TempDir dir: File) {
        val source = """
            enum class Plan { Free, Trial, Paid }
            fun left(p: Plan, k: Plan, xs: List<Int>, n: Int, ok: Boolean) = when (val s = p) {
                (if (xs.any { it > 0 }) k else Plan.Trial) -> (when { n == 1 -> s == Plan.Trial; n == 2 -> s == Plan.Paid; else -> false }) && ok
                else -> false
            }
            fun right(p: Plan, k: Plan, xs: List<Int>, n: Int, ok: Boolean) = when (val s = p) {
                (if (xs.any { it > 0 }) k else Plan.Trial) -> ok && (when { n == 1 -> s == Plan.Trial; n == 2 -> s == Plan.Paid; else -> false })
                else -> false
            }
            fun guard(p: Plan, k: Plan, xs: List<Int>, n: Int) = when (val s = p) {
                (if (xs.any { it > 0 }) k else Plan.Trial) -> false
                Plan.Free if (when { n == 1 -> s == Plan.Trial; n == 2 -> s == Plan.Paid; else -> false }) -> true
                else -> false
            }
            @Suppress("mutakt") fun observe() = listOf(
                left(Plan.Trial, Plan.Paid, listOf(-1), 1, true),
                right(Plan.Paid, Plan.Paid, listOf(1), 2, true),
                guard(Plan.Free, Plan.Paid, listOf(1), 1),
            )
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog)
        val sites = MutantCatalog.read(catalog)
        val skipped = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }
            .filter { it[0] == "dispatch_skipped" && "reason=rewritten result" in it[4] }
        assertEquals(listOf(3, 3, 7, 7, 12, 12), skipped.map { it[2].toInt() }.sorted())
        val comparisons = sites.filter { it.operator == "NegateEquality" }
        assertEquals(listOf(12, 12), comparisons.map { it.line })
        assertEquals(listOf(true, true, false), loader.call("observe"))
    }
}
