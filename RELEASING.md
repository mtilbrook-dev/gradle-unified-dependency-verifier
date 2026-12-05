# Releasing

Releases go to the [Gradle Plugin Portal](https://plugins.gradle.org) from GitHub Actions
(`.github/workflows/release.yml`). Artifacts are signed with the PGP key in the repository secrets.

## Secrets

| Secret | Used for |
|---|---|
| `GRADLE_PUBLISH_KEY`, `GRADLE_PUBLISH_SECRET` | Plugin Portal API key and secret (from your Portal account's API Keys page) |
| `ORG_GRADLE_PROJECT_signingKey` | ASCII-armored private PGP key |
| `ORG_GRADLE_PROJECT_signingKeyId` | Key ID (the last 8 hex characters of the signing subkey) |
| `ORG_GRADLE_PROJECT_signingPassword` | Passphrase of the key |

## Steps

1. Set `version` in `plugin/build.gradle.kts` and the version shown in the README's `Use` section. Merge to `main`.
2. Tag the merge commit and push the tag. The tag must be `v` plus the version, or the workflow stops:

   ```bash
   git tag v0.1.0 && git push origin v0.1.0
   ```

3. The workflow builds and tests, then runs `publishPlugins`.

To check the publication without uploading, run the **Release** workflow by hand from the Actions tab. It runs
`publishPlugins --validate-only`. Tick **publish** to upload from the selected ref instead.

The Portal does not allow replacing a published version, so release a new version rather than re-running an old tag.
