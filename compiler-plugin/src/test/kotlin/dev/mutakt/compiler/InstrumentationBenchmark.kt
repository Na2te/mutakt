package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.Locale
import javax.tools.ToolProvider

/** Opt-in benchmark entry point. Compilation and process startup are outside measured samples. */
object InstrumentationBenchmark {
    private const val baseline = "a83701f6f5cdd1749ce0ace32d7d802c7245f413"
    private const val sourcePath = "runtime/src/main/java/dev/mutakt/runtime/MutantSwitch.java"
    private const val module = ":comparison"
    private const val warmups = 5
    private const val samples = 9

    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size <= 3) { "arguments: [forks] [rounds per sample] [previous runtime JAR]" }
        val forks = args.getOrNull(0)?.toInt() ?: 3
        val rounds = args.getOrNull(1)?.toInt() ?: 512
        require(forks > 0 && rounds > 0)
        val root = File("compiler-plugin/build/tmp/benchmarkInstrumentation").apply { mkdirs() }
        val work = Files.createTempDirectory(root.toPath(), "run-").toFile()
        val previous = runtimeJar(args.getOrNull(2)?.let(::File) ?: compilePreviousRuntime(work), File(work, "previous.jar"))
        val current = runtimeJar(locationOf(MutantSwitch::class.java), File(work, "current.jar"))
        val source = File("benchmarks/instrumentation/Comparisons.kt").readText()
        val comparison = "value < pivot"
        val line = source.lineSequence().indexOfFirst { comparison in it } + 1
        require(line > 0 && source.indexOf(comparison) == source.lastIndexOf(comparison))
        val plain = compile(source, enabled = false) as URLClassLoader
        val catalog = File(work, "mutants.tsv")
        val compiled = compile(source, catalog = catalog, module = module) as URLClassLoader
        val mutants = MutantCatalog.read(catalog)
        val boundary = mutants.single { it.line == line && it.operator == "ConditionalBoundary" }.id
        val expected = reference(plain, rounds)
        val edited = compile(source.replace(comparison, "value <= pivot"), enabled = false) as URLClassLoader
        val expectedBoundary = edited.use { reference(it, rounds) }
        check(expected.first != expectedBoundary.first && expected.batch != expectedBoundary.batch) {
            "the inputs must distinguish the selected boundary mutation"
        }

        val otherModule = ":other#" + boundary.substringAfterLast('#')
        val cases = listOf(
            Case("plain", plain, null, "", expected),
            Case("previous/off", compiled, previous, "", expected),
            Case("current/off", compiled, current, "", expected),
            Case("previous/other-module", compiled, previous, otherModule, expected),
            Case("current/other-module", compiled, current, otherModule, expected),
            Case("previous/active", compiled, previous, boundary, expectedBoundary),
            Case("current/active", compiled, current, boundary, expectedBoundary),
        )
        val measurements = cases.associateWith { mutableListOf<Timing>() }
        println("JVM=${System.getProperty("java.runtime.version")} ${System.getProperty("java.vm.name")} OS=${System.getProperty("os.name")} ${System.getProperty("os.arch")}")
        println("baseline=${args.getOrNull(2) ?: baseline} mutants=${mutants.size} selected=$boundary forks=$forks warmups=$warmups samples=$samples rounds=$rounds values=16384 heap=128m")
        for (fork in 0 until forks) {
            // Rotate the order so the current runtime is not always measured after the previous one.
            val order = if (fork % 2 == 0) cases else cases.reversed()
            for (case in order) {
                val timing = measure(case, rounds)
                measurements.getValue(case) += timing
                println("fork=${fork + 1} case=${case.name} first_call_us=${format(timing.firstMicros)} " +
                    "median_ns/value=${format(median(timing.samples))} checksum=${case.expected.batch} " +
                    "samples=${timing.samples.joinToString(",") { format(it) }}")
            }
        }
        for ((case, timings) in measurements) {
            println("case=${case.name} first_call_us=${format(median(timings.map { it.firstMicros }))} " +
                "median_of_fork_medians_ns/value=${format(median(timings.map { median(it.samples) }))}")
        }
        compiled.close()
        plain.close()
    }

    private data class Reference(val first: Int, val batch: Long)
    private data class Case(val name: String, val loader: URLClassLoader, val runtime: File?, val id: String, val expected: Reference)
    private data class Timing(val firstMicros: Double, val samples: List<Double>)

    private fun reference(loader: ClassLoader, rounds: Int) =
        Reference(loader.call("classify", 0, 0) as Int, loader.call("batch", rounds) as Long)

    private fun measure(case: Case, rounds: Int): Timing {
        val classes = File(case.loader.getURLs().single().toURI())
        val classpath = listOfNotNull(classes, case.runtime, locationOf(Unit::class.java)).joinToString(File.pathSeparator)
        val java = File(System.getProperty("java.home"), "bin/java").path
        val process = ProcessBuilder(java, "-Xms128m", "-Xmx128m", "-Dmutakt.mutant=${case.id}", "-cp", classpath,
            "SourceKt", rounds.toString(), warmups.toString(), samples.toString(), case.expected.batch.toString())
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val output = process.inputStream.bufferedReader().use { it.readLines() }
        check(process.waitFor() == 0 && output.size == samples + 1) { "${case.name} did not finish all $samples samples: $output" }
        val (firstNanos, firstValue) = output.first().split('\t')
        check(firstValue.toInt() == case.expected.first)
        val times = output.drop(1).map { line ->
            val (nanos, checksum) = line.split('\t')
            check(checksum.toLong() == case.expected.batch)
            nanos.toLong() / (rounds * 16_384.0)
        }
        return Timing(firstNanos.toLong() / 1_000.0, times)
    }

    private fun compilePreviousRuntime(work: File): File {
        val source = File(work, "MutantSwitch.java")
        val git = ProcessBuilder("git", "show", "$baseline:$sourcePath")
            .redirectOutput(source).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        check(git.waitFor() == 0) { "Git must contain $baseline, or pass its runtime JAR as argument 3" }
        val output = File(work, "previous").apply { mkdirs() }
        val exit = ToolProvider.getSystemJavaCompiler().run(null, null, null,
            "--release", "8", "-Xlint:-options", "-encoding", "UTF-8", "-d", output.path, source.path)
        check(exit == 0) { "previous runtime compilation failed" }
        return output
    }

    private fun runtimeJar(input: File, jar: File): File {
        if (input.isFile) return input
        require(input.isDirectory) { "missing runtime: $input" }
        // Make first invocation comparable as well: both workers load the runtime from a JAR.
        val jarTool = java.util.spi.ToolProvider.findFirst("jar").orElseThrow()
        check(jarTool.run(System.out, System.err, "--create", "--file", jar.path, "-C", input.path, ".") == 0)
        return jar
    }

    private fun median(values: List<Double>): Double {
        val sorted = values.sorted()
        return (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2
    }

    private fun format(number: Double) = String.format(Locale.ROOT, "%.3f", number)
    private fun locationOf(type: Class<*>) = File(type.protectionDomain.codeSource.location.toURI())
}
