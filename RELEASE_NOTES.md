Initial release of mutakt, a Kotlin mutation testing tool.

- Opt-in mutation compilation for Kotlin/JVM, with ordinary JARs and distributions kept free of mutation code.
- Short circuits, constant branches and contradictory comparisons exclude independently unreachable mutants from the score and JVM method budget. The compiler tracks ordering between immutable primitive operands, including across nested branches and after a guard returns.
- The runner checks catalog headers, IDs and source positions before judging. The runtime accepts the exact decimal ID emitted by the compiler.
- Module scores and aggregate reports check each verdict against the source point in its own task's catalog. Repeated IDs across suites still merge.
- Documentation JARs include the public files listed in `release-files.txt`. The release verifier checks for additional files under `docs/`, `examples/` and `keys/`.
- Kotlin `when` assigns grouped and repeated keys their own `NegateEquality` mutants. This includes integer, character and string switches, nullable keys, floating-point comparisons, and Kotlin or Java enum entries mixed with guards and runtime properties. Key evaluation preserves Kotlin's handling of hash collisions, `NaN`, signed zero and unexpected nulls.
- Enum entry constructor arguments, source-written Boolean operators in `when` guards and the keys above can introduce new mutants and shift later numeric IDs.
- Isolated test processes, baseline verification, killed/surviving/timed-out verdicts and a TSV report with failing tests.
- Gradle task execution for hooks, split test workers and native framework filters; direct JUnit Platform execution for simple suites.
- Configuration cache support, JaCoCo runtime compatibility and power-assert diagnostics.
- Android local JVM unit tests with AGP 9 built-in Kotlin, separate per-variant mutation outputs and ordinary APK/AAR isolation. Device instrumentation execution is not supported in this release.
- Under Gradle execution, a Gradle timeout or lock wait that stops a run is never a verdict, and the `test` task's `timeout` bounds only the first run without mutants.
- Kotlin 2.4.21; Gradle 8.3 and newer; Java 17 or newer for the build and Java 11 or newer for tests.

Install using the plugin ID `io.github.na2te.mutakt`, with Maven Central in plugin management and dependency
repositories. Run `./gradlew mutate -Pmutakt=true`. See the README for exact compatibility and limitations, and
`examples/jvm` for a minimal project that produces one killed and one surviving mutant.
