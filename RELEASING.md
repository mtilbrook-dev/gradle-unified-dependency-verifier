# Releasing

Every merge to `main` is released to the [Gradle Plugin Portal](https://plugins.gradle.org) by the `release` job at the
end of `.github/workflows/ci.yml`. The job needs every other CI job, so nothing is released unless the tests and the
sample pass. Hosts marked `untested` (macOS x86_64, Windows) report without failing the run, so they do not block a
release. Artifacts are signed with the PGP key in the repository secrets. There is nothing to tag or bump by hand:
`version` in `plugin/build.gradle.kts` only matters for local builds.

## Version

The new version comes from the last GitHub release and the title of the merged pull request:

| PR title starts with | Bump | Example |
|---|---|---|
| `major` | major | 1.4.2 to 2.0.0 |
| `patch` | patch | 1.4.2 to 1.4.3 |
| anything else | minor (the default) | 1.4.2 to 1.5.0 |

The match ignores case. With no release yet, the first one is 0.1.0. A push to `main` that did not come from a pull
request is not released. After publishing, the workflow creates the `vX.Y.Z` GitHub release that the next run reads, so
do not delete releases or create them by hand. If a publish fails, no release is created and the next merge works out the
same version again.

The Portal does not allow replacing a published version. Keep the README's `Use` version in step with the latest release.

## Secrets

| Secret | Used for |
|---|---|
| `GRADLE_PUBLISH_KEY`, `GRADLE_PUBLISH_SECRET` | Plugin Portal API key and secret |
| `ORG_GRADLE_PROJECT_signingKey` | ASCII-armored private PGP key |
| `ORG_GRADLE_PROJECT_signingKeyId` | Key ID (the last 8 hex characters of the signing subkey) |
| `ORG_GRADLE_PROJECT_signingPassword` | Passphrase of the key |

## Checking without publishing

Run the **CI** workflow by hand from the Actions tab on any branch. After the tests, its `release` job runs `publishPlugins --validate-only` for the
next version, and uploads and tags nothing.
