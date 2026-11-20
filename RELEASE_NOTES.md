Initial release of mutakt, a Kotlin mutation testing tool.

- Opt-in mutation compilation for Kotlin/JVM, with ordinary JARs and distributions kept free of mutation code.
- Constant short circuits and unselected constant branches leave independently unreachable mutants out of the score and JVM method budget.
- Kotlin `when` supports grouped and computed `Int` and `Char` constants, Kotlin enum groups, nullable enum keys and guarded enum literals. Partially instrumented enum branches preserve the original key and null evaluation order.
- Enum entry constructor arguments and explicit Boolean operators in `when` guards can introduce new mutants and shift later numeric IDs.
- Isolated test processes, baseline verification, killed/surviving/timed-out verdicts and a TSV report with failing tests.
- Gradle task execution for hooks, split test workers and native framework filters; direct JUnit Platform execution for simple suites.
- Configuration cache support, JaCoCo runtime compatibility and power-assert diagnostics.
- Android local JVM unit tests with AGP 9 built-in Kotlin, separate per-variant mutation outputs and ordinary APK/AAR isolation. Device instrumentation execution is not supported in this release.
- Under Gradle execution, a Gradle timeout or lock wait that stops a run is never a verdict, and the `test` task's `timeout` bounds only the first run without mutants.
- Kotlin 2.4.21; Gradle 8.3 and newer; Java 17 or newer for the build and Java 11 or newer for tests.

Install using the plugin ID `io.github.na2te.mutakt`, with Maven Central in plugin management and dependency
repositories. Run `./gradlew mutate -Pmutakt=true`. See the README for exact compatibility and limitations, and
`examples/jvm` for a minimal project that produces one killed and one surviving mutant.
