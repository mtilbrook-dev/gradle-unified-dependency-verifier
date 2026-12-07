# Releasing

Both jobs live at the end of `.github/workflows/ci.yml` and need every other CI job, so nothing is published unless the
tests and the sample pass. Hosts marked `untested` (macOS x86_64, Windows) report without failing the run, so they do not
block anything. Artifacts are signed with the PGP key in the repository secrets. `version` in `plugin/build.gradle.kts`
only matters for local builds.

## Snapshots

Every merge to `main` publishes `<next version>-SNAPSHOT` to GitHub Packages
(`https://maven.pkg.github.com/mtilbrook-dev/gradle-unified-dependency-verifier`). The Plugin Portal does not accept
snapshots, so they cannot go there. GitHub Packages requires a token with `read:packages` even for a public repository.

The next version is the last GitHub release with its minor part increased. If the merged pull request's title starts with
`major` or `patch` (any case), that part is increased instead. A push to `main` that did not come from a pull request is
treated as a minor bump.

## Releases

Run the **CI** workflow by hand from the Actions tab on `main` and choose `minor` (the default), `major` or `patch`. After
the tests pass, the `release` job publishes the next version to the [Gradle Plugin Portal](https://plugins.gradle.org) and
creates the `vX.Y.Z` GitHub release. With no release yet, the first one is 0.1.0.

| Bump | Example, from 1.4.2 |
|---|---|
| `major` | 2.0.0 |
| `minor` | 1.5.0 |
| `patch` | 1.4.3 |

The next run reads the latest GitHub release, so do not delete releases or create them by hand. If a publish fails, no
release is created and the next run works out the same version again. The Portal does not allow replacing a published
version. Keep the README's `Use` version in step with the latest release.

Tick **dry-run** to check the publication instead. It runs `publishPlugins --validate-only` for the next version, uploads
and tags nothing, and can run on any branch.

## Secrets

| Secret | Used for |
|---|---|
| `GRADLE_PUBLISH_KEY`, `GRADLE_PUBLISH_SECRET` | Plugin Portal API key and secret (releases) |
| `ORG_GRADLE_PROJECT_signingKey` | ASCII-armored private PGP key |
| `ORG_GRADLE_PROJECT_signingKeyId` | Key ID (the last 8 hex characters of the signing subkey) |
| `ORG_GRADLE_PROJECT_signingPassword` | Passphrase of the key |

Snapshots authenticate with the workflow's own `GITHUB_TOKEN`.
