package dev.mutakt.runner

import dev.mutakt.compiler.MutantCatalog
import org.junit.platform.engine.discovery.DiscoverySelectors.selectClasspathRoots
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import org.junit.platform.launcher.listeners.SummaryGeneratingListener
import java.io.File

/**
 * `--catalog <file> --report <file> --test-classes <dir>[:<dir>…]`
 *
 * Run on the module's test runtime classpath plus this runner.
 */
fun main(args: Array<String>) {
    val options = args.toList().chunked(2).associate { (name, value) -> name to value }
    val catalog = File(options.getValue("--catalog"))
    val report = File(options.getValue("--report"))
    val testRoots = options.getValue("--test-classes").split(File.pathSeparator).map { File(it).toPath() }.toSet()

    val runTests = {
        val request = LauncherDiscoveryRequestBuilder.request().selectors(selectClasspathRoots(testRoots)).build()
        val listener = SummaryGeneratingListener()
        LauncherFactory.create().execute(request, listener)
        listener.summary.testsFoundCount > 0 && listener.summary.totalFailureCount == 0L
    }
    val exit = MutationRunner(runTests).run(MutantCatalog.read(catalog), report)
    // halt, not exit: a timed-out mutant may still be spinning on a non-daemon thread it started.
    Runtime.getRuntime().halt(exit)
}
