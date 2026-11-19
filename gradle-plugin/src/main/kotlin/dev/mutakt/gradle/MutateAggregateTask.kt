package dev.mutakt.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.tasks.*
import org.gradle.work.DisableCachingByDefault
import java.io.File

/** Aggregate only reports executed or verified up-to-date in this build. */
@DisableCachingByDefault(because = "Selection depends on mutation tasks executed in this invocation")
abstract class MutateAggregateTask : DefaultTask() {
    @get:InputFiles @get:PathSensitive(PathSensitivity.NONE)
    abstract val reportFiles: ConfigurableFileCollection
    @get:InputFiles @get:PathSensitive(PathSensitivity.NONE)
    abstract val catalogFiles: ConfigurableFileCollection
    @get:InputFiles @get:PathSensitive(PathSensitivity.NONE)
    abstract val reasonFiles: ConfigurableFileCollection
    @get:Internal abstract val reportPaths: MapProperty<String, String>
    @get:Internal abstract val catalogPaths: MapProperty<String, String>
    @get:Internal abstract val reasonPaths: MapProperty<String, String>
    /** Per-task run metadata files, listed in tasks.tsv. Absent when an older plugin class registered the task. */
    @get:Internal abstract val metadataPaths: MapProperty<String, String>
    @get:Internal abstract val current: MapProperty<String, Boolean>
    @get:OutputFile abstract val report: RegularFileProperty
    @get:OutputFile abstract val taskReport: RegularFileProperty

    @TaskAction
    fun aggregate() {
        val target = report.get().asFile
        val metadata = taskReport.get().asFile
        val runMetadataFiles = metadataPaths.get().values.map { File(it).canonicalFile }
        val compilerFiles = catalogFiles.files + catalogFiles.files.flatMap(::scopeFiles)
        val inputs = (reportFiles.files + compilerFiles + reasonFiles.files).map { it.canonicalFile }.toSet() + runMetadataFiles
        if (target.canonicalFile in inputs || metadata.canonicalFile in inputs || target.canonicalFile == metadata.canonicalFile) {
            throw GradleException("mutakt: aggregate outputs must not overwrite input reports, catalogs or each other")
        }
        val metadataFiles = metadataPaths.get()
        if (runMetadataFiles.distinct().size != runMetadataFiles.size) {
            throw GradleException("mutakt: mutation tasks must use distinct run metadata files before aggregation")
        }
        val reports = reportPaths.get().toSortedMap()
        if (reports.values.map { File(it).canonicalFile }.distinct().size != reports.size) {
            throw GradleException("mutakt: mutation tasks must use distinct report destinations before aggregation")
        }
        target.delete()
        metadata.delete()
        val catalogs = catalogPaths.get()
        val reasons = reasonPaths.get()
        val selected = current.get()
        val lines = mutableListOf<String>()
        val expected = mutableListOf<String>()
        val taskRows = mutableListOf("task\tcurrent\treport\tcatalog\treason\tmetadata")
        for ((task, path) in reports) {
            val valid = selected[task] == true
            val source = File(path)
            val catalog = catalogs[task].orEmpty().takeIf { it.isNotEmpty() }?.let(::File)
            if (valid && !source.isFile) throw GradleException("mutakt: current report is missing for $task: $path")
            if (valid) lines += source.readLines()
            if (catalog?.isFile == true) {
                val rows = catalog.readLines()
                if (rows.firstOrNull() != "id\toperator\tfile\tline\tcolumn") {
                    throw GradleException("mutakt: invalid catalog for $task: $catalog")
                }
                expected += rows.drop(1).filter { it.isNotBlank() }.map { row ->
                    val fields = row.split('\t')
                    if (fields.size != 5) throw GradleException("mutakt: invalid catalog row for $task")
                    (fields.take(4) + "SURVIVED" + fields[4]).joinToString("\t")
                }
            }
            val reason = if (!valid) "skipped in this invocation; previous report excluded" else
                reasons[task]?.let(::File)?.takeIf { it.isFile }?.readText().orEmpty()
            taskRows += listOf(task, valid.toString(), path, catalog?.path.orEmpty(), reason, metadataFiles[task].orEmpty()).joinToString("\t", transform = ::escape)
        }
        val rows = aggregateMutationRows(lines)
        val catalogRows = aggregateMutationRows(expected)
        // Also detects a report ID referring to a different source point than the current catalog.
        aggregateMutationRows(expected + lines)
        val expectedIds = catalogRows.map { it[0] }.toSet()
        val judgedIds = rows.map { it[0] }.toSet()
        if (!expectedIds.containsAll(judgedIds)) throw GradleException("mutakt: report contains mutations absent from selected catalogs")
        val missing = (expectedIds - judgedIds).size
        val skipped = reports.keys.count { selected[it] != true }
        val unresolved = rows.count { it[4] == "CRASHED" || it[4] == "UNSTABLE" }
        val caught = rows.count { it[4] == "KILLED" || it[4] == "TIMED_OUT" }
        target.parentFile.mkdirs()
        metadata.parentFile.mkdirs()
        target.writeText(rows.joinToString("\n", postfix = if (rows.isEmpty()) "" else "\n") { it.joinToString("\t") })
        metadata.writeText(taskRows.joinToString("\n", postfix = "\n"))
        val score = when {
            missing > 0 || skipped > 0 || unresolved > 0 -> "score unavailable"
            rows.isEmpty() -> "no mutations judged"
            else -> "score ${caught.toLong() * 100 / rows.size}%"
        }
        logger.lifecycle("mutakt: aggregate ${rows.size} unique mutants, $missing unjudged, $unresolved unresolved, $skipped skipped tasks, $score")
        logger.lifecycle("mutakt: aggregate report at ${target.toURI()}")
    }

    private fun escape(value: String) = value.replace("\\", "\\\\").replace("\t", "\\t").replace("\r", "\\r").replace("\n", "\\n")
}
