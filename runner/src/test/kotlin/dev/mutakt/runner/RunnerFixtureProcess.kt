package dev.mutakt.runner

import dev.mutakt.runtime.MutantSwitch
import dev.mutakt.testing.IsolatedMutantRuntime
import java.io.File
import java.net.URLClassLoader

private const val RUNNER_MAIN = "dev.mutakt.runner.TestRunMain"
private const val OUTER_MUTANT = "mutakt.runnerUnderTest"

internal val fixtureMainClass: String
    get() = if (java.lang.Boolean.getBoolean("mutakt.selfRunner")) SelfTestRunnerMain::class.java.name else RUNNER_MAIN

internal fun fixtureJvmArgs(args: List<String>): List<String> {
    val options = listOfNotNull(System.getProperty("mutakt.testCoverageAgent")) + args
    return if (fixtureMainClass == RUNNER_MAIN) options else options + "-D$OUTER_MUTANT=${MutantSwitch.getActiveMutant()}"
}

/** Launch the same production runner with the classpath and JVM options required by each JUnit fixture. */
internal fun runnerFixtureProcess(
    workDir: File,
    testRunArgs: List<String>,
    jvmArgs: List<String> = emptyList(),
    extraClasspath: List<File> = emptyList(),
    runtimeClasspath: List<File> = System.getProperty("java.class.path").split(File.pathSeparator).map(::File),
): ForkedTests {
    return ForkedTests(
        java = File(ProcessHandle.current().info().command().get()),
        classpath = runtimeClasspath + extraClasspath,
        jvmArgs = fixtureJvmArgs(jvmArgs),
        mainClass = fixtureMainClass,
        testRunArgs = testRunArgs, workDir = workDir, rootDir = workDir,
    )
}

/** The runner under test and the fixtures it discovers each get their own mutation runtime. */
internal object SelfTestRunnerMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val worker = SelfTestRunnerMain::class.java.classLoader
        val production = MutationRunner::class.java.protectionDomain.codeSource.location
        IsolatedMutantRuntime(worker).use { outer ->
            outer.active = requireNotNull(System.getProperty(OUTER_MUTANT))
            // Load the runner from its real production classes. JUnit uses the worker context loader
            // for test classes, so even fixture code querying MutantSwitch sees its own selection.
            val dependencies = object : ClassLoader(outer) {
                override fun loadClass(name: String, resolve: Boolean): Class<*> {
                    if (name.startsWith("dev.mutakt.runner.")) throw ClassNotFoundException(name)
                    return super.loadClass(name, resolve)
                }
            }
            URLClassLoader(arrayOf(production), dependencies).use { runner ->
                runner.loadClass(RUNNER_MAIN).getMethod("main", Array<String>::class.java).invoke(null, args)
            }
        }
    }
}
