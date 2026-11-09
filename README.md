# mutakt

Mutation testing for Kotlin, built as a Kotlin compiler plugin.

Mutation testing plants one small bug (a *mutant*) in your code, such as `>=` turned into `>`, and runs your
tests. If a test fails, the mutant is *killed*. If every test passes, it *survived*: no test checks what that
code does.

Existing JVM tools mutate bytecode, so on Kotlin they also mutate code the compiler
generated (null checks, data class members, coroutine state machines, Compose
`$changed` masks) and flood reports with mutants no test can kill. mutakt mutates
the IR before lowering and skips the comparisons the compiler adds there.

All mutants are compiled into one build ("mutant schemata"):

```kotlin
if (isMutantActive(":app", 17)) a >= b else a < b
```

A runner switches the active mutant between test runs, so there is no
recompilation per mutant.

## Status

Early development. Not published yet. Kotlin/JVM modules with JUnit Platform tests
work. Android and Kotlin Multiplatform modules are not mutated yet; Android is next.

## Usage

You need a Kotlin/JVM module whose tests run on the JUnit Platform, and Gradle 8.3 or newer running on Java 17
or newer ([compatibility](#compatibility)).

**1. Get mutakt.** Until the first release, run `./gradlew publishToMavenLocal` in a mutakt checkout. It puts the
Gradle plugin and `io.github.na2te:mutakt-{runtime,runner,compiler-plugin}` into `~/.m2`. Including the checkout
with `includeBuild` does not work.

**2. Add `mavenLocal()`** to both repository blocks of `settings.gradle.kts`:

```kotlin
pluginManagement {
    repositories {
        mavenLocal()  // the Gradle plugin
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        mavenLocal()  // the runtime, runner and compiler plugin that -Pmutakt=true adds
        mavenCentral()
    }
}
```

If your build declares repositories in its build files, add the second `mavenLocal()` there.

**3. Apply the plugin:**

```kotlin
plugins {
    kotlin("jvm") version "2.4.21"
    id("io.github.na2te.mutakt") version "0.1.0-SNAPSHOT"
}

dependencies {  // your usual JUnit setup
    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test { useJUnitPlatform() }
```

**4. Run it:**

```
./gradlew mutate -Pmutakt=true
```

```
> Task :mutate
mutakt: judging 2 mutants; the tests run once without mutants, then once per mutant
mutakt: judged 1 of 2 mutants
mutakt: judged 2 of 2 mutants

> Task :mutateSummary
mutakt: 2 mutants, 1 survived, score 50%
  survived  src/main/kotlin/Age.kt:1:25  ConditionalBoundary
mutakt: report at file:/home/me/app/build/mutakt/report.tsv
```

`Age.kt` holds `fun isAdult(age: Int) = age >= 18`, and the only test checks `isAdult(30)`. The survivor turned
`>=` into `>`, and no test checks `isAdult(18)`. A run takes about (mutants + 1) × (time of the test suite +
about 1 s to start a JVM).

Mutants are compiled in only with `-Pmutakt=true`, so regular builds are unaffected.
The full report is written to `build/mutakt/report.tsv`.

### Multi-module builds

Apply the plugin to every module you want mutated, and declare both plugins in the root build file:

```kotlin
plugins {  // root build.gradle.kts; modules then apply kotlin("jvm") and id("io.github.na2te.mutakt")
    kotlin("jvm") version "2.4.21" apply false
    id("io.github.na2te.mutakt") version "0.1.0-SNAPSHOT" apply false
}
```

`./gradlew mutate -Pmutakt=true` at the root runs the `mutate` task of every module, one module at a time.

Each module judges its mutants with its own tests. A module without test classes is skipped with a warning,
even if another module's tests exercise its code.

- If mutakt cannot see the Kotlin Gradle plugin, the build stops with `mutakt cannot see the Kotlin Gradle plugin
  from project ':app'`. Declare the Kotlin plugin next to mutakt or in the root build file, as above.
- A module that applies mutakt without `kotlin("jvm")` (Android, Kotlin Multiplatform, plain Java, for example
  through `subprojects {}`) builds as usual, without mutants or a `mutate` task. With `-Pmutakt=true` it prints
  `mutakt: project ':x' is not mutated because only Kotlin/JVM modules (org.jetbrains.kotlin.jvm) are supported for now`.

## How `mutate` runs your tests

Every test run (once without mutants, then once per mutant) starts a fresh JVM, so state in memory never leaks
from one run into the next, but files and databases on disk do. That JVM uses these settings of your `test` task:

| Setting | Example |
|---|---|
| JDK | `kotlin { jvmToolchain(17) }` |
| JVM arguments, heap size, assertions | `jvmArgs(...)`, `maxHeapSize`, `enableAssertions` |
| System properties | `systemProperty("mode", "x")` |
| Environment variables | `environment("MODE", "x")` |
| Working directory | `workingDir = file("work")` |
| Tags and engines | `useJUnitPlatform { excludeTags("slow") }` |
| Test class patterns | `exclude("**/*IT*")` |
| Classpath and test classes | `classpath += files("extra")`, `testClassesDirs = ...` |
| Tasks it depends on | `dependsOn(prepareTestData)` |

`filter { includeTestsMatching(...) }` is not applied. mutakt prints a warning, and the tests the
filter leaves out run too.

`finalizedBy`, `doFirst` and `doLast` of `test` are not followed either. If your tests need them, for example
to stop a test server, add them to `mutate` as well: `tasks.named("mutate") { finalizedBy(stopServer) }`.

## Parallel runs (opt-in)

By default mutakt runs one test JVM at a time. You can let it run several at once:

```kotlin
mutakt {
    maxParallelForks = 4
}
```

Each test JVM runs your **whole test suite** against a different mutant, so the same test runs
in several JVMs at the same time. This is not the same as Gradle's `test { maxParallelForks }`,
which splits test classes across JVMs so that a test never runs alongside itself. Tests that are
safe there can still collide here.

### Risks

Each of these can make verdicts wrong. Turn parallel runs on only if your tests are free of them.

| Risk | What happens | Wrong verdict |
|---|---|---|
| Tests use a fixed file, directory or database (a file under the project directory, a SQLite file, a shared dev database) | Runs overwrite or lock each other | **KILLED** by a failure the mutant did not cause, so the score is too high. Rarely **SURVIVED** because a run read another run's data |
| Tests open a fixed network port | Only one JVM can bind it | **KILLED** |
| CPU contention | Runs get slower than the run without mutants, which runs alone. mutakt multiplies the time limit by `maxParallelForks`, but a busy machine can still exceed it | **TIMED_OUT**, which counts as killed |
| Memory | Up to `maxParallelForks` JVMs run at once. A JVM that runs out of memory ends without results | **KILLED** |
| Timing-sensitive tests | They fail more often under load | **KILLED** |

### What mutakt does about it

- The run without mutants always runs alone.
- The time limit is multiplied by `maxParallelForks`, so a mutant that never finishes is detected that much later.
- Every test run gets a new, empty `java.io.tmpdir`, deleted when the run ends. Links inside it
  (symbolic links, Windows junctions) are removed without following them, so their targets are never touched.
- Each JVM running at the same time gets a number from 1 to `maxParallelForks` in the system properties
  `mutakt.worker` and `org.gradle.test.worker`. Gradle's `test` task sets the latter too, so tests that
  already pick ports or paths from it keep working.
- A warning is printed whenever more than one test JVM may run at once.

### How to decide

Run `mutate` once with `maxParallelForks = 1` and once with the value you want, and compare the two
`build/mutakt/report.tsv` files. If they differ, some tests are affected: keep `1`, or make those tests
pick their ports and paths from `mutakt.worker`.

## Compatibility

| | Supported |
|---|---|
| Modules | Kotlin/JVM (`kotlin("jvm")`), `main` sources only. Android and Kotlin Multiplatform are not mutated yet |
| Java | 17 or newer for Gradle, 11 or newer for tests (JUnit 6 itself needs 17, so use JUnit 5 there); your code may target Java 8 or newer |
| Kotlin | 2.4.21 only — compiler plugins are tied to one Kotlin version; `-Pmutakt=true` builds on other versions stop with a message |
| JUnit | 5 and 6 (runs on your project's JUnit Platform version); Kotest, JUnit 4 and TestNG through their engines |
| Gradle | 8.3 or newer, tested with 8.3 and 9.8.2. On older versions every build that applies mutakt stops |

For JUnit 4 or TestNG, keep `useJUnit()` or `useTestNG()` and add the engine. `mutate` prints these lines when it
finds no engine:

```kotlin
testRuntimeOnly("org.junit.vintage:junit-vintage-engine:6.1.3")  // JUnit 4, or kotlin("test") without useJUnitPlatform()
testRuntimeOnly("org.junit.support:testng-engine:1.0.6")        // TestNG
```

## Mutation operators

| Operator | Mutation |
|---|---|
| `NegateComparison` | `a < b` ↔ `a >= b`, `a <= b` ↔ `a > b` |
| `ConditionalBoundary` | `a < b` ↔ `a <= b`, `a > b` ↔ `a >= b` |
| `NegateEquality` | `a == b` ↔ `a != b` (including `Float`·`Double`), but not the branch checks of `when (x) { 1 -> ... }` |

Where they apply:

| Mutated | Not mutated |
|---|---|
| Functions, lambdas, getters, constructors, default arguments | `const val` |
| Property initializers, `init` blocks | Enum entry arguments |
| | Code the compiler generates (data class members, the null checks of `?.` and `?:`) |

## Modules

How the pieces fit together (Korean): [docs/ARCHITECTURE.ko.md](docs/ARCHITECTURE.ko.md)

| Module | Purpose |
|---|---|
| `runtime` | The switch instrumented code reads at each mutation point |
| `compiler-plugin` | Inserts mutants into the IR and writes the mutant catalog |
| `runner` | Runs the tests once per mutant and records each verdict |
| `gradle-plugin` | Wires the compiler plugin into builds and adds the `mutate` task |
