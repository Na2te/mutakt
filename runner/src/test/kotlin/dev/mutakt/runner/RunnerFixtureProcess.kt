package dev.mutakt.runner

import dev.mutakt.runtime.MutantSwitch
import dev.mutakt.testing.IsolatedMutantRuntime
import java.io.File
import java.net.URLClassLoader

private const val RUNNER_MAIN = "dev.mutakt.runner.TestRunMain"
private const val OUTER_MUTANT = "mutakt.runnerUnderTest"

/** Launch the same production runner with the classpath and JVM options required by each JUnit fixture. */
internal fun runnerFixtureProcess(
    workDir: File,
    testRunArgs: List<String>,
    jvmArgs: List<String> = emptyList(),
    extraClasspath: List<File> = emptyList(),
    runtimeClasspath: List<File> = System.getProperty("java.class.path").split(File.pathSeparator).map(::File),
): ForkedTests {
    val selfTest = java.lang.Boolean.getBoolean("mutakt.selfRunner")
    val testJvmArgs = listOfNotNull(System.getProperty("mutakt.testCoverageAgent")) + jvmArgs
    return ForkedTests(
        java = File(ProcessHandle.current().info().command().get()),
        classpath = runtimeClasspath + extraClasspath,
        jvmArgs = if (selfTest) testJvmArgs + "-D$OUTER_MUTANT=${MutantSwitch.getActiveMutant()}" else testJvmArgs,
        mainClass = if (selfTest) SelfTestRunnerMain::class.java.name else RUNNER_MAIN,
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
