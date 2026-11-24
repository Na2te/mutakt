package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.InvocationTargetException

/**
 * A handler of exceptions starts with the facts of the places in its try that can throw, so a body that contradicts the
 * guard that throws is unreachable. Any other way into the handler keeps that body: a call, a cast or unboxing, a division,
 * an earlier place that can throw, or a handler that also catches errors.
 *
 * A line ending in `// dead` or `// live` holds one `x == 7` test. It has a mutant exactly when it is live. Each live line
 * is also run, because a handler body that can run must not lose its mutants.
 */
class CatchReachabilityTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    private val source = """
        @Suppress("mutakt") fun maybeFail(on: Boolean) { if (on) throw IllegalStateException("late") }
        @Suppress("mutakt", "UNCHECKED_CAST") fun <T> hole(): T = null as T
        @Suppress("mutakt") fun take(value: Int) {}

        fun guardOnly(x: Int, y: Int): Int {
            try { if (x < y) throw IllegalStateException(); return 1 } catch (e: IllegalStateException) {
                if (x >= y) return if (x == 7) 2 else 3 // dead
                return if (x == 7) 4 else 5 // live
            }
        }
        fun guardAndIo(x: Int, y: Int): Int {
            try { if (x < y) throw IllegalStateException(); maybeFail(x >= y); return 1 } catch (e: IllegalStateException) {
                if (x >= y) return if (x == 7) 2 else 3 // live
                return 4
            }
        }
        fun callFirst(x: Int, y: Int): Int {
            try { maybeFail(x >= y); if (x < y) throw IllegalStateException(); return 1 } catch (e: IllegalStateException) {
                if (x >= y) return if (x == 7) 2 else 3 // live
                return 4
            }
        }
        fun forgedUnboxing(x: Int, y: Int): Int {
            try { if (x < y) throw IllegalStateException(); val forged: Int = hole(); take(forged); return 1 } catch (e: RuntimeException) {
                if (x >= y) return if (x == 7) 2 else 3 // live
                return 4
            }
        }
        fun forgedArgument(x: Int, y: Int): Int {
            try { if (x < y) throw IllegalStateException(); take(hole()); return 1 } catch (e: RuntimeException) {
                if (x >= y) return if (x == 7) 2 else 3 // live
                return 4
            }
        }
        fun division(x: Int, y: Int, z: Int): Int {
            try { if (x < y) throw IllegalStateException(); return 10 / z } catch (e: RuntimeException) {
                if (x >= y) return if (x == 7) 2 else 3 // live
                return 4
            }
        }
        fun errors(x: Int, y: Int): Int {
            try { if (x < y) throw IllegalStateException(); return 1 } catch (e: Throwable) {
                if (x >= y) return if (x == 7) 2 else 3 // live
                return 4
            }
        }
        fun unrelated(x: Int, y: Int, z: Int): Int {
            try { if (x < y) throw IllegalStateException(); return 1 } catch (e: IllegalStateException) {
                if (z > 0) return if (x == 7) 2 else 3 // live
                if (x < y) return if (x == 7) 4 else 5 // live
                return 6
            }
        }
        fun doubles(x: Double, y: Double): Int {
            try { if (x < y) throw IllegalStateException(); return 1 } catch (e: IllegalStateException) {
                if (x >= y) return if (x == 7.0) 2 else 3 // dead
                if (!(x >= y)) return if (x == 7.0) 4 else 5 // live
                return 6
            }
        }
    """.trimIndent()

    private val lines = source.lines()

    @Test
    fun `a handler keeps its bodies unless the guard that throws contradicts them`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(source, catalog, arguments = listOf("-Xverify-ir=error"))
        val sites = MutantCatalog.read(catalog)
        var checked = 0
        lines.forEachIndexed { index, line ->
            val live = line.endsWith("// live")
            if (live || line.endsWith("// dead")) {
                checked++
                val found = sites.any { it.line == index + 1 && it.operator == "NegateEquality" }
                assertEquals(live, found, line)
            }
        }
        assertEquals(12, checked)

        fun call(name: String, vararg args: Any?): Any? =
            try { loader.call(name, *args) } catch (e: InvocationTargetException) { e.targetException.javaClass.name }
        // Each handler body that stays can run, which is why it must not lose its mutants.
        assertEquals(5, call("guardOnly", 1, 2))
        assertEquals(1, call("guardOnly", 2, 1))
        assertEquals(3, call("guardAndIo", 2, 1))
        assertEquals(3, call("callFirst", 2, 1))
        assertEquals(3, call("forgedUnboxing", 2, 1))
        assertEquals(3, call("forgedArgument", 2, 1))
        assertEquals(3, call("division", 2, 1, 0))
        assertEquals(5, call("unrelated", 1, 2, 0))
        assertEquals(3, call("unrelated", 1, 2, 1))
        assertEquals(5, call("doubles", 1.0, 2.0))
        assertEquals(1, call("doubles", Double.NaN, 1.0))
        assertEquals(1, call("doubles", 2.0, 1.0))
    }
}
