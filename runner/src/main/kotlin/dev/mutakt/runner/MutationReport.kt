package dev.mutakt.runner

import dev.mutakt.compiler.Mutant
import java.io.File

enum class Status { KILLED, SURVIVED, TIMED_OUT }

data class MutantResult(val mutant: Mutant, val status: Status) {
    val id get() = mutant.id
}

/** Tab-separated results, appended one line per mutant so an aborted run can resume. */
object MutationReport {
    fun append(report: File, mutant: Mutant, status: Status) {
        report.parentFile?.mkdirs()
        report.appendText("${mutant.id}\t${mutant.operator}\t${mutant.file}\t${mutant.line}\t$status\n")
    }

    fun read(report: File): List<MutantResult> {
        if (!report.exists()) return emptyList()
        return report.readLines().filter { it.isNotBlank() }.map { line ->
            val (id, operator, file, number, status) = line.split('\t')
            MutantResult(Mutant(id.toInt(), operator, file, number.toInt()), Status.valueOf(status))
        }
    }
}
