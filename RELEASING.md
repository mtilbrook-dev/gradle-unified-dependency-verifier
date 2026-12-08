# Releasing

## On every merge to `main`

The `publish-check` job at the end of `.github/workflows/ci.yml` runs once every other CI job has passed. It runs
`publishPlugins --validate-only` for the next version, which checks the build, the PGP signing and the Plugin Portal
credentials without uploading or tagging anything. Hosts marked `untested` (macOS x86_64, Windows) report without failing
the run, so they do not block it.

## Making a release

Run the **Release** workflow by hand from the Actions tab on `main` and choose `minor` (the default), `major` or `patch`.
It does not run the tests, since the merge it releases has already passed CI. It publishes the next version to the
[Gradle Plugin Portal](https://plugins.gradle.org), signed with the PGP key in the repository secrets, then creates the
`vX.Y.Z` GitHub release. Wait for the CI run on the latest merge to finish, and check its **Publish dry run** job passed,
before starting a release.

The next version is the last GitHub release with the chosen part increased. With no release yet, the first one is 0.1.0.

| Bump | Example, from 1.4.2 |
|---|---|
| `major` | 2.0.0 |
| `minor` | 1.5.0 |
| `patch` | 1.4.3 |

The next run reads the latest GitHub release, so do not delete releases or create them by hand. If a publish fails, no
release is created and the next run works out the same version again. The Portal does not allow replacing a published
version. `version` in `plugin/build.gradle.kts` only matters for local builds, and the Portal rejects snapshots. Keep the
README's `Use` version in step with the latest release.

## Signing key

Signing uses three repository secrets. Create a key with a separate signing subkey and store only the subkey, so the
primary secret key stays off GitHub:

```bash
gpg --quick-generate-key "Name <email>" rsa4096 cert 2y     # certify-only primary key
gpg --quick-add-key <fingerprint> rsa4096 sign 2y           # signing subkey
gpg --list-secret-keys --keyid-format long --with-subkey-fingerprint
gpg --armor --export-secret-subkeys <fingerprint>           # the whole output, BEGIN and END lines included
```

- `ORG_GRADLE_PROJECT_signingKey` is that exported armored secret subkey.
- `ORG_GRADLE_PROJECT_signingPassword` is the key's passphrase.
- `ORG_GRADLE_PROJECT_signingKeyId` is the last 8 characters of the *signing subkey's* fingerprint, not the primary
  key's.

CI runs `.github/scripts/check-signing-key.sh` before publishing. It requires all three, imports the key into a throwaway
keyring, signs a test string, and prints the key IDs that are valid for `signingKeyId`, without printing the key. The
same script works locally with the three variables exported.

## Secrets

| Secret | Used for |
|---|---|
| `GRADLE_PUBLISH_KEY`, `GRADLE_PUBLISH_SECRET` | Plugin Portal API key and secret |
| `ORG_GRADLE_PROJECT_signingKey` | ASCII-armored secret signing subkey (`gpg --armor --export-secret-subkeys`) |
| `ORG_GRADLE_PROJECT_signingKeyId` | Last 8 hex characters of the signing subkey's fingerprint |
| `ORG_GRADLE_PROJECT_signingPassword` | Passphrase of the signing key |
