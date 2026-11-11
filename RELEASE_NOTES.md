Initial release of mutakt, a Kotlin mutation testing tool.

- Opt-in mutation compilation for Kotlin/JVM, with ordinary JARs and distributions kept free of mutation code.
- Isolated test processes, baseline verification, killed/surviving/timed-out verdicts and a TSV report with failing tests.
- Gradle task execution for hooks, split test workers and native framework filters; direct JUnit Platform execution for simple suites.
- Configuration cache support, JaCoCo runtime compatibility and power-assert diagnostics.
- Kotlin 2.4.21; Gradle 8.3 and newer; Java 17 or newer for the build and Java 11 or newer for tests.

Install using the plugin ID `io.github.na2te.mutakt`, with Maven Central in plugin management and dependency
repositories. Run `./gradlew mutate -Pmutakt=true`. See the README for exact compatibility and limitations, and
`examples/jvm` for a minimal project that produces one killed and one surviving mutant.
