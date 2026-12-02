## mutakt 0.2.1

- Mutation tests now use environment variables set or removed in `afterEvaluate` even when the build script has already realized the `mutate` task. The direct JUnit and Gradle execution modes both use the final test environment.
- Kotlin calls such as `VarHandle.set` now compile with mutation testing enabled. The call can be removed by a mutant, and its receiver and arguments still run in order.
- In Gradle execution mode, `mutate` forwards builds included on the command line with `--include-build`. Tests can depend on tasks from those builds.

For installation and usage, see the [English guide](README.md) or [한국어 사용 가이드](README.ko.md). [Previous release](https://github.com/Na2te/mutakt/releases/tag/v0.2.0)
