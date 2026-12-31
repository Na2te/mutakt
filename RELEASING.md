# Releasing mutakt

The publication route is Maven Central for all five artifacts and the Gradle plugin marker. Consumers add
`mavenCentral()` to `pluginManagement.repositories` as well as dependency repositories. A Plugin Portal account
is not required for this route. Publishing does not change the GitHub repository's visibility.

| Artifact | Coordinates |
|---|---|
| Gradle plugin | `io.github.na2te:mutakt-gradle-plugin` |
| Plugin marker | `io.github.na2te.mutakt:io.github.na2te.mutakt.gradle.plugin` |
| Kotlin 2.4.21 compiler plugin | `io.github.na2te:mutakt-compiler-plugin` |
| Kotlin 2.5.0 compiler plugin | `io.github.na2te:mutakt-compiler-plugin-kotlin-2.5.0` |
| Runner | `io.github.na2te:mutakt-runner` |
| Runtime | `io.github.na2te:mutakt-runtime` |

All artifacts share one version. Releases use `MAJOR.MINOR.PATCH`, optionally with a prerelease suffix such as
`-rc.1`. The root `gradle.properties` sets the development snapshot. The release workflow overrides it with
`-PreleaseVersion` for every artifact. Each compiler plugin targets one exact Kotlin version.
Changing Kotlin compatibility requires a new mutakt release and updated examples. Corrections to a published
version require a new version number.

## One-time publishing setup

1. Verify the `io.github.na2te` namespace in the [Central Portal](https://central.sonatype.org/register/namespace/).
2. Generate a [Portal user token](https://central.sonatype.org/publish/generate-portal-token/).
3. Prepare a release signing key and make its public key discoverable as described in
   [Central's signing instructions](https://central.sonatype.org/publish/requirements/gpg/).
4. Set `CENTRAL_USERNAME`, `CENTRAL_PASSWORD`, `SIGNING_KEY` (ASCII-armored private key), and `SIGNING_PASSWORD`
   as GitHub Actions secrets in the repository or its `release` environment. Leave the password empty only for
   an unprotected key. Do not commit credentials or put them in workflow inputs.

The local verification key used during development is not a release identity and must never be used for a
public release. The signed bundle contains detached signatures, not the private key.

The project release public key is committed at `keys/mutakt-release.asc` and published at
`keyserver.ubuntu.com`. Its fingerprint is `0AD7 D101 9ADE D724 C590 96C0 E16C 1912 1B35 B0B3`,
with validity through 2028-11-10. The signed-bundle verifier uses `gpgv` to check all signatures against
this key. Set `GPGV` to its executable path when it is not on PATH (for example Git for Windows' `usr/bin/gpgv.exe`).

## Release procedure

1. Update the release notes, both READMEs and the example plugin versions. Merge the reviewed changes and wait for `CI` to pass on that exact `main` commit.
2. Run the `Release` workflow on `main` with the intended version and **publish unchecked**. This builds the
   candidate and checks installation in a separate project using only repository artifacts. It does not upload
   to Central. Review the `release-candidate` artifact.
3. Run the same workflow and version with **publish checked**. It repeats local verification, signs and verifies
   all publications, uploads a user-managed deployment, waits for Central validation, and publishes it.
4. The workflow then installs from public repositories with a new Gradle user home and no local repository. It
   verifies normal tests, `KILLED`/`SURVIVED` results and an unmutated JAR. Only after that does it create tag
   `vVERSION` and the GitHub release.

Central credentials and signing credentials are supplied only to the steps that need them. Configuration
caching is disabled for signing. CI and dry runs need no publishing secrets.

If publication times out, inspect the deployment ID in the log or `deployment.json` from the workflow artifact
before retrying. A successful Central publication cannot be overwritten. If Central succeeded but the public
installation or GitHub release step failed, rerun the installation check against that published version and
record the release against the original commit; do not publish a second bundle for the same version.

## Local candidate verification

`release-files.txt` lists the public files under `docs/`, `examples/` and `keys/` for documentation JARs.
Update the list when adding or retiring a distributed example or document.

Use Java 17 or newer to build and make a JDK 17 available for the example's toolchain. The commands below use
`0.0.0-local` for the candidate so its artifacts have distinct coordinates from the public release.
Run them from the repository root. The `prepare` command creates `build/mutakt-install` and requires
that path to be unused. On PowerShell, use
`$repoUri = node -p "require('node:url').pathToFileURL('build/release-repository').href"` for the first
line and `gradlew.bat` for each wrapper.

```sh
repoUri=$(node -p "require('node:url').pathToFileURL('build/release-repository').href")
./gradlew releaseBundle "-PreleaseVersion=0.0.0-local" -PunsignedRelease=true --no-configuration-cache
node scripts/verify-release.mjs build/release-repository 0.0.0-local --unsigned
node scripts/release-smoke.mjs prepare build/mutakt-install
./build/mutakt-install/gradlew -p build/mutakt-install test jar "-PmutaktVersion=0.0.0-local" "-PmutaktRepository=$repoUri"
./build/mutakt-install/gradlew -p build/mutakt-install mutate jar -Pmutakt=true "-PmutaktVersion=0.0.0-local" "-PmutaktRepository=$repoUri"
node scripts/release-smoke.mjs verify build/mutakt-install 2.4.21
./build/mutakt-install/gradlew -p build/mutakt-install test jar -PkotlinVersion=2.5.0 "-PmutaktVersion=0.0.0-local" "-PmutaktRepository=$repoUri"
./build/mutakt-install/gradlew -p build/mutakt-install mutate jar -Pmutakt=true -PkotlinVersion=2.5.0 "-PmutaktVersion=0.0.0-local" "-PmutaktRepository=$repoUri"
node scripts/release-smoke.mjs verify build/mutakt-install 2.5.0
```

For signing, set `SIGNING_KEY` and `SIGNING_PASSWORD` in the environment, omit `unsignedRelease`, and run the
verifier without `--unsigned`. Runtime Javadoc includes its Java API; all documentation JARs contain the usage
guides in English and Korean, license, release notes and independent JVM/Android examples. They are available from Maven Central
even when the GitHub repository is private. Generated example outputs and local SDK settings are excluded.
Sources are included for all implementation artifacts. Marker
publications are POM-only. The verifier checks metadata, checksums, companion JARs and cryptographic signatures;
Central performs the publishing validation. See [Central's requirements](https://central.sonatype.org/publish/requirements/).

A local installation check is not evidence that the artifacts are publicly available.
