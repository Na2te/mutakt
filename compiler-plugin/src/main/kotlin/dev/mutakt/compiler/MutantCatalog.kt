package dev.mutakt.compiler

import java.io.File

/** One inserted mutant: where it is and which operator made it. */
data class Mutant(val id: Int, val operator: String, val file: String, val line: Int)

/** Tab-separated list of mutants, one per line, read back by the runner. */
object MutantCatalog {
    private const val HEADER = "id\toperator\tfile\tline"

    fun write(target: File, mutants: List<Mutant>) {
        target.parentFile?.mkdirs()
        target.writeText(
            mutants.joinToString("\n", prefix = "$HEADER\n") { "${it.id}\t${it.operator}\t${it.file}\t${it.line}" },
        )
    }

    fun read(source: File): List<Mutant> = source.readLines().drop(1).filter { it.isNotBlank() }.map { line ->
        val (id, operator, file, number) = line.split('\t')
        Mutant(id.toInt(), operator, file, number.toInt())
    }
}
