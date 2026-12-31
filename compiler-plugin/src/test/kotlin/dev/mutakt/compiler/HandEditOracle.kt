package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.Assertions.assertEquals
import java.io.File
import java.lang.reflect.InvocationTargetException

internal data class Thrown(val type: Class<out Throwable>, val message: String?)

/** [name]을 불러 돌려준 값, 던졌으면 예외 타입과 메시지. */
fun ClassLoader.outcome(name: String, vararg args: Any?): Any? = try {
    call(name, *args)
} catch (e: InvocationTargetException) {
    e.targetException.run { Thrown(javaClass, message) }
}

/**
 * [source]를 평소 빌드, 변이체를 모두 끈 계측 빌드, 변이체를 하나씩 켠 계측 빌드로 부르고 손으로 고친 함수와 견줌.
 *
 * [source]의 최상위 함수는 한 줄에 하나씩 둠. 변이체가 있는 줄의 함수 `f`에 연산자 `Op`의 변이체가 하나면, 같은 변경을
 * 손으로 한 함수를 [edits]에 `fun f_Op(…)`로 줌. 만들어진 변이체의 (함수, 연산자)가 [edits]의 열쇠와 정확히 같아야 함.
 * [inputs]는 함수마다 넣어 볼 인자 하나씩의 목록임.
 *
 * @return 계측 빌드의 변이체 목록
 */
fun assertMatchesHandEdits(
    dir: File,
    source: String,
    edits: Map<Pair<String, String>, String>,
    inputs: Map<String, List<Any?>>,
): List<Mutant> {
    val plain = compile(source, enabled = false)
    val catalog = File(dir, "mutants.tsv")
    val mutated = compile(source, catalog)
    val oracle = compile(source + "\n" + edits.values.joinToString("\n"), enabled = false)
    val lines = source.lines()
    fun functionAt(line: Int) = Regex("""fun (?:<[^>]*> )?(\w+)""").find(lines[line - 1])!!.groupValues[1]

    val mutants = MutantCatalog.read(catalog)
    assertEquals(edits.keys, mutants.map { functionAt(it.line) to it.operator }.toSet(), "$mutants")
    assertEquals(edits.size, mutants.size, "$mutants")
    try {
        activeMutant = NO_MUTANT
        for ((function, arguments) in inputs) for (argument in arguments) {
            assertEquals(plain.outcome(function, argument), mutated.outcome(function, argument), "$function($argument) without a mutant")
        }
        for (mutant in mutants) {
            val function = functionAt(mutant.line)
            activeMutant = mutant.id
            for (argument in inputs.getValue(function)) {
                assertEquals(
                    oracle.outcome("${function}_${mutant.operator}", argument), mutated.outcome(function, argument),
                    "$function($argument) with $mutant",
                )
            }
        }
    } finally {
        activeMutant = NO_MUTANT
    }
    return mutants
}
