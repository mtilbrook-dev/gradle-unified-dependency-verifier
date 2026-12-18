# Unified Dependency Verifier

A Gradle settings plugin that gives every module one `module.lockfile`. It holds the versions, classpaths, SHA-256
checksums, PGP signing keys and source repositories of everything the module resolves. It drives both of Gradle's
built-in mechanisms, dependency locking and dependency verification, and pins every dependency to the repository it
came from.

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
format=2
module=:app
type=kotlin-jvm
hosts=linux-aarch64,linux-x86_64,macos-aarch64,macos-x86_64
configurations=compileClasspath,runtimeClasspath,…

[com.squareup.okhttp3:okhttp-jvm:5.1.0]
transitive=compileClasspath,runtimeClasspath
repository=https://repo.maven.apache.org/maven2
file=okhttp-jvm-5.1.0.jar sha256=9b2c… pgp=1D217F8475EEE9F19AB8DD6B793FD5751A0F0780

[org.jetbrains.skiko:skiko-awt-runtime-linux-x64:0.9.4.2]
transitive=runtimeClasspath@linux-x86_64
repository=https://repo.maven.apache.org/maven2
file=skiko-awt-runtime-linux-x64-0.9.4.2.jar sha256=0603… pgp=… host=linux-x86_64
```

- `direct` and `transitive` are locked classpaths. `@host` limits one to some hosts.
- `tooling` is any other configuration (compilers, annotation processing tools, `buildscript`). Its files are verified,
  its versions are not locked. `(metadata)` marks parent POMs and BOMs.
- `repository` is the URL of the repository that served the component (see [Repositories](#repositories)).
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

## Repositories

Each component records the repository that served it, and it is then only looked up there. A repository declared
earlier, or added later, cannot take over a dependency, even if it serves a file with the same checksum. Gradle's
`exclusiveContent` does the same thing by hand.

- Repositories are identified by URL, without a trailing slash. A `file:` repository inside the build is recorded
  relative to it (`file:libs/repo`), and one in the home directory as `file:~/…`, so that every checkout agrees.
- A component that comes from several repositories, for example from the Plugin Portal for a buildscript and from Maven
  Central for a classpath, lists them all. When modules disagree, every module's repositories are allowed.
- A version that no lockfile mentions may come from the repositories of the module's other versions. So a version
  range is not looked up anywhere else either, and a dependency confusion attack through a new version fails.
- When a pinned repository goes away or changes its URL, for example to move to a mirror or proxy, the build fails with
  Gradle's `Could not find …`. Regenerate to record the new repository.
- Components of repositories without a URL, like `flatDir`, are not pinned, and such repositories serve no pinned
  component. Lockfiles of format 1, written before repositories were recorded, are still read, and their components
  are not pinned until they are regenerated.

## Properties

All start with `dev.tilbrook.dependencyVerifier.` and can be set in `gradle.properties` or with `-P`.

| Property | Default | |
|---|---|---|
| `enabled` | `true` | Turns all enforcement off when `false` |
| `locking` | `true` | Enforce versions |
| `verification` | `true` | Enforce checksums and signatures |
| `repositories` | `true` | Only look up each locked component in the repositories it came from |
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
- **Repositories** are pinned in the same place. Each repository Gradle resolves with is wrapped in the filter Gradle
  itself uses for `content { }`, which also applies when Gradle picks a version from a range. Content filters declared
  through public API would not do: the repositories of `pluginManagement` cannot be changed any more once the settings
  plugin has been resolved through them. Resolvers only know a repository by a hash of its configuration, so the plugin
  keeps track of every repository the build declares, in settings, projects and buildscripts, to find its URL.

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
- A configuration that calls `resolutionStrategy.disableDependencyVerification()` is neither verified nor pinned to
  repositories.
- Gradle does not verify snapshots. Their versions are locked and their files are not recorded.
- Resolving other hosts downloads their files. With Kotlin/Native targets that is several hundred MB per host, once.
- Gradle's messages about failed verification suggest editing `verification-metadata.xml`. Run
  `generateModuleLockfile` instead.

## Develop

```bash
./gradlew build
```

The build applies the plugin to itself: `gradle/bootstrap` compiles it from the sources in `plugin/`, and its
`module.lockfile`s lock and verify the build's own dependencies. After changing a dependency, run

```bash
./gradlew generateModuleLockfile build
```

and commit the changed lockfiles and `gradle/module-lock.keys`. `gradle/bootstrap` itself resolves before the plugin
exists, so its dependencies (the Kotlin DSL plugin) are not verified.

`sample/` is a build with one module of each type that uses the plugin from source.

[CI](.github/workflows/ci.yml) runs the tests on Linux and macOS, x86_64 and aarch64, and on Windows. It also builds the
plugin and the sample with their lockfiles enforced, then generates them again without a key server and fails if
anything changed.
Windows and macOS x86_64 have never been tested, so their failures are reported without failing the run.
