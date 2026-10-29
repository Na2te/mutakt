# mutakt

Mutation testing for Kotlin and Android, built as a Kotlin compiler plugin.

Existing JVM tools mutate bytecode, so on Kotlin they also mutate code the compiler
generated (null checks, data class members, coroutine state machines, Compose
`$changed` masks) and flood reports with mutants no test can kill. mutakt mutates
the IR before lowering, so only code you wrote is touched.

All mutants are compiled into one build ("mutant schemata"):

```kotlin
if (isMutantActive(17)) a >= b else a < b
```

A runner switches the active mutant between test runs, so there is no
recompilation per mutant — and the same APK can be used for on-device tests.

## Status

Early development. Not published yet. Kotlin/JVM modules with JUnit Platform tests
work; Android (unit and on-device tests) is next.

## Usage

```kotlin
plugins {
    kotlin("jvm") version "2.4.21"
    id("io.github.na2te.mutakt")
}
```

```
./gradlew mutate -Pmutakt=true
```

```
mutakt: 2 mutants, 1 survived, score 50%
  survived  Age.kt:1  ConditionalBoundary
```

Mutants are compiled in only with `-Pmutakt=true`, so regular builds are unaffected.
The full report is written to `build/mutakt/report.tsv`.

## Compatibility

| | Supported |
|---|---|
| Java | 17 or newer (artifacts target Java 17) |
| Kotlin | 2.4.21 only — compiler plugins are tied to one Kotlin version; other versions stop with a message |
| JUnit | 5 and 6 (runs on your project's JUnit Platform version) |
| Gradle | Tested with 9.8.2 |

## Mutation operators

| Operator | Mutation |
|---|---|
| `NegateComparison` | `a < b` ↔ `a >= b`, `a <= b` ↔ `a > b` |
| `ConditionalBoundary` | `a < b` ↔ `a <= b`, `a > b` ↔ `a >= b` |
| `NegateEquality` | `a == b` ↔ `a != b` (including `Float`·`Double`) |

## Modules

How the pieces fit together (Korean): [docs/ARCHITECTURE.ko.md](docs/ARCHITECTURE.ko.md)

| Module | Purpose |
|---|---|
| `runtime` | The switch instrumented code reads at each mutation point |
| `compiler-plugin` | Inserts mutants into the IR and writes the mutant catalog |
| `runner` | Runs the tests once per mutant and records each verdict |
| `gradle-plugin` | Wires the compiler plugin into builds and adds the `mutate` task |
