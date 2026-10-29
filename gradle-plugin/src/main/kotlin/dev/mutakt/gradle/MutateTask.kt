package dev.mutakt.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import java.io.File
import javax.inject.Inject

/** Exit code of the runner asking for a fresh JVM after a mutant timed out. */
private const val EXIT_RESTART = 3

@DisableCachingByDefault(because = "Runs the whole test suite once per mutant; caching the report is rarely a win")
abstract class MutateTask @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:Classpath
    abstract val classpath: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val testClassesDirs: ConfigurableFileCollection

    @get:Optional
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val catalog: RegularFileProperty

    @get:OutputFile
    abstract val report: RegularFileProperty

    @TaskAction
    fun mutate() {
        if (!catalog.isPresent) throw GradleException("mutakt: run with -Pmutakt=true so the code is compiled with mutants")
        val reportFile = report.get().asFile.apply { delete() }
        do {
            val result = exec.javaexec {
                it.classpath = classpath
                it.mainClass.set("dev.mutakt.runner.MainKt")
                it.args(
                    "--catalog", catalog.get().asFile.path,
                    "--report", reportFile.path,
                    "--test-classes", testClassesDirs.files.filter(File::exists).joinToString(File.pathSeparator),
                )
                it.isIgnoreExitValue = true
            }
            if (result.exitValue != 0 && result.exitValue != EXIT_RESTART) {
                throw GradleException("mutakt runner failed with exit code ${result.exitValue}")
            }
        } while (result.exitValue == EXIT_RESTART)
        summarize(reportFile)
    }

    private fun summarize(reportFile: File) {
        // id, operator, file, line, status — written by dev.mutakt.runner.MutationReport.
        val rows = reportFile.readLines().filter { it.isNotBlank() }.map { it.split('\t') }
        val survivors = rows.filter { it[4] == "SURVIVED" }
        val score = if (rows.isEmpty()) 100 else (rows.size - survivors.size) * 100 / rows.size
        logger.lifecycle("mutakt: ${rows.size} mutants, ${survivors.size} survived, score $score%")
        survivors.forEach { logger.lifecycle("  survived  ${File(it[2]).name}:${it[3]}  ${it[1]}") }
        logger.lifecycle("mutakt: report at ${reportFile.toURI()}")
    }
}
