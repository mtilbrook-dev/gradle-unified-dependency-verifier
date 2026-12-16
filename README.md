# Unified Dependency Verifier

A Gradle settings plugin that gives every module one `module.lockfile`. It holds the versions, classpaths, SHA-256
checksums and PGP signing keys of everything the module resolves, and drives both of Gradle's built-in mechanisms:
dependency locking and dependency verification.

Requires Gradle 9.5 or newer and JDK 17. Tested with Gradle 9.5.1, 9.7.1, 9.8.2 and 9.9.2 on JDK 21, on macOS aarch64
and on Linux aarch64 and x86_64 (the latter emulated with QEMU). macOS x86_64, Windows and other JDKs have not been tried.

## Use

```kotlin
// settings.gradle.kts
plugins {
  id("dev.tilbrook.unified-dependency-verifier") version "0.1.0"
}
```

Nothing has to be applied to modules. The settings plugin detects what each one is:

| Module | Detected by | Plugin applied |
|---|---|---|
| Kotlin Multiplatform | `org.jetbrains.kotlin.multiplatform` | `…unified-dependency-verifier.kotlin-multiplatform` |
| Android | `com.android.base`, `com.android.kotlin.multiplatform.library` | `…unified-dependency-verifier.android` |
| Kotlin/JVM | `org.jetbrains.kotlin.jvm` | `…unified-dependency-verifier.kotlin-jvm` |
| Java | `java-base` | `…unified-dependency-verifier.java` |

## Tasks

| Task | Where | What it does |
|---|---|---|
| `generateModuleLockfile` | every module | Resolves every configuration and writes `module.lockfile` |
| `configureModuleLockValidation` | every module, part of `check` | Configures locking and verification, then compares the module with its lockfile |
| `mergeModuleLockfiles` | root project | Merges all modules into `gradle.lockfile` at the project root |

Adding the plugin changes nothing yet: as long as no module has a `module.lockfile`, nothing is locked or verified, and
every build says so. Enforcement starts with the first lockfile. From then on every module needs one, so a new module
fails until its lockfile is generated.

On CI a build without any lockfile fails instead, so that deleting them all cannot switch enforcement off unnoticed. CI
is detected by the `CI` environment variable, which GitHub Actions, GitLab CI and most other CI services set. Set
`requireLockfiles` where it is not, as on Jenkins.

Generate with your usual build tasks, at least the first time and after upgrading plugins:

```bash
./gradlew generateModuleLockfile build
```

Some plugins download tools through detached configurations that cannot be found in advance, such as Node.js for
Kotlin/JS. Running the tasks that use them lets the plugin see them. They are kept by the root module, marked
`(captured)`. Commit every `module.lockfile` and `gradle/module-lock.keys`.

**Generating trusts what your repositories serve at that moment**, and enforcement is off for that whole invocation, as
with Gradle's own `--write-locks`. Review the diff.

## The lockfile

```ini
format=1
module=:app
type=kotlin-jvm
hosts=linux-aarch64,linux-x86_64,macos-aarch64,macos-x86_64
configurations=compileClasspath,runtimeClasspath,…

[com.squareup.okhttp3:okhttp-jvm:5.1.0]
transitive=compileClasspath,runtimeClasspath
file=okhttp-jvm-5.1.0.jar sha256=9b2c… pgp=1D217F8475EEE9F19AB8DD6B793FD5751A0F0780

[org.jetbrains.skiko:skiko-awt-runtime-linux-x64:0.9.4.2]
transitive=runtimeClasspath@linux-x86_64
file=skiko-awt-runtime-linux-x64-0.9.4.2.jar sha256=0603… pgp=… host=linux-x86_64
```

- `direct` and `transitive` are locked classpaths. `@host` limits one to some hosts.
- `tooling` is any other configuration (compilers, annotation processing tools, `buildscript`). Its files are verified,
  its versions are not locked. `(metadata)` marks parent POMs and BOMs.
- `pgp` is a key whose signature was checked. `pgp-unknown` is a key that could not be obtained and `pgp-failed` a
  signature that is wrong. Files with either are still verified by checksum, and generating warns about them.

Everything is read from resolution results in a task action, after all build logic has run. Substitutions, constraints,
platforms and conflict resolution are already applied. Apart from `(captured)` files, output does not depend on the host
that generates it, on parallelism, or on which modules are generated together. A dependency the module declares itself is
`direct`, also in classpaths that reach it by depending on the module, like those of Android tests.

`gradle/module-lock.keys` holds only the primary keys and the subkeys that signed something. User ids and self-signatures
are left out: they vary between key servers, and Gradle does not look at them, nor at expiry or revocation. Generating
looks keys up there first, so a key server is only needed for new keys.

## Hosts

Every module is resolved for Linux and macOS, on x86_64 and aarch64, whichever machine generates it. Windows is off by
default. Three kinds of host dependence are handled:

- **Classifiers**, like `protoc:osx-aarch_64` or `aapt2:linux`. The counterparts are fetched from the same repository.
- **Module names**, like `skiko-awt-runtime-macos-arm64`. The graph is resolved again with the counterpart, including
  its own dependencies.
- **Attributes** (`org.gradle.native.operatingSystem` and `.architecture`). The graph is resolved again with other values.

## Properties

All start with `dev.tilbrook.dependencyVerifier.` and can be set in `gradle.properties` or with `-P`.

| Property | Default | |
|---|---|---|
| `enabled` | `true` | Turns all enforcement off when `false` |
| `locking` | `true` | Enforce versions |
| `verification` | `true` | Enforce checksums and signatures |
| `requireLockfiles` | `true` on CI | Fail a build that has no `module.lockfile` at all, instead of enforcing nothing |
| `signatures` | `true` | Check PGP signatures as well as checksums |
| `windows` | `false` | Also resolve Windows |
| `ignoredConfigurations` | | Regex of classpaths that are not locked |
| `keyServers` | `keyserver.ubuntu.com`, `keys.openpgp.org` | Used when generating. Empty means none |
| `host` | this machine | Pretend to be another host, for example `linux-x86_64` |

Anything but `true` or `false` is an error, so that a typo does not disable enforcement.

## How it works

Gradle resolves dependencies before the first task runs, so a task alone would be too late to configure anything. When
settings have been evaluated, every `module.lockfile` is parsed. If there is none, and none is required, nothing is
configured. Otherwise they are translated into Gradle's native formats under `.gradle/unified-dependency-verifier`:

- **Locking** uses public API: `dependencyLocking.lockFile` points to the derived lock state. Classpaths that are not in
  the lockfile fail to resolve, where Gradle alone would leave them unlocked.
- **Verification** has no public hook. Gradle binds `gradle/verification-metadata.xml` while it resolves the settings
  plugin itself. The plugin creates Gradle's own verifier for the derived metadata and puts it into Gradle's services
  before any project is configured. This relies on internals, all of it in the `internal` package. If
  a Gradle version moves them, the build fails instead of running unverified.

An existing `gradle/verification-metadata.xml` and `verification-keyring.keys` stay in effect. The configuration
cache is supported. With isolated projects, only enforcement of Java modules has been tested.

## Limits

- The settings plugin's own classpath is resolved before it can verify anything. Pin it with a vendored or otherwise
  trusted repository if that matters to you.
- `buildSrc` and included builds are separate builds and must apply the plugin themselves.
- Files not downloaded through Gradle dependency resolution are out of reach. Kotlin/Native's LLVM and sysroots in
  `~/.konan` are an example, as are Gradle itself (use `distributionSha256Sum`) and the Android SDK.
- Dependencies that a build script adds only on some hosts, other than by name, classifier or attribute, cannot be seen from
  another host.
- Like Gradle's locking, declaring a version *lower* than the locked one is not an error. The locked version is used.
- The checksum of a POM that only points to Gradle module metadata is recorded but not enforced, as in Gradle itself.
  Nothing but the pointer is read from it. Without the pointer it is verified like any other POM.
- The `aapt2` Google publishes for Linux is x86_64 only, so Android resources cannot be built on Linux aarch64 without
  emulation. It is still verified there.
- Newer JDKs are expected to warn about reflection on final fields, which putting the verifier in place needs.
- Gradle does not verify snapshots. Their versions are locked and their files are not recorded.
- Resolving other hosts downloads their files. With Kotlin/Native targets that is several hundred MB per host, once.
- Gradle's messages about failed verification suggest editing `verification-metadata.xml`. Run
  `generateModuleLockfile` instead.

## Develop

```bash
./gradlew build
```

`sample/` is a build with one module of each type that uses the plugin from source.

[CI](.github/workflows/ci.yml) runs the tests on Linux and macOS, x86_64 and aarch64, and on Windows. It also builds the
sample with its lockfiles enforced, then generates them again without a key server and fails if anything changed.
Windows and macOS x86_64 have never been tested, so their failures are reported without failing the run.
