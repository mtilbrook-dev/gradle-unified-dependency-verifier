#!/usr/bin/env bash
# Checks the PGP signing key that CI passes to Gradle, without printing it. Reads the same environment variables
# Gradle does, all three of which must be set: ORG_GRADLE_PROJECT_signingKey (the armored secret subkey),
# ORG_GRADLE_PROJECT_signingPassword and ORG_GRADLE_PROJECT_signingKeyId (the last 8 characters of the signing subkey's
# fingerprint). It imports the key into a throwaway keyring, signs a test string with it, and lists the key IDs that are
# valid for signingKeyId.
set -uo pipefail

key="${ORG_GRADLE_PROJECT_signingKey:-}"
password="${ORG_GRADLE_PROJECT_signingPassword:-}"
key_id="${ORG_GRADLE_PROJECT_signingKeyId:-}"

fail() {
  echo "::error::$1"
  exit 1
}

[ -n "$key" ] || fail "The ORG_GRADLE_PROJECT_signingKey secret is empty or not set. Export the signing subkey with: gpg --armor --export-secret-subkeys <fingerprint>"
case "$key" in
  *"BEGIN PGP PRIVATE KEY BLOCK"*) ;;
  *"BEGIN PGP PUBLIC KEY BLOCK"*) fail "ORG_GRADLE_PROJECT_signingKey holds the public key. Use gpg --armor --export-secret-subkeys, not --export" ;;
  *) fail "ORG_GRADLE_PROJECT_signingKey is not an ASCII-armored private key. It must start with -----BEGIN PGP PRIVATE KEY BLOCK-----" ;;
esac

home="$(mktemp -d)"
trap 'gpgconf --homedir "$home" --kill all >/dev/null 2>&1; rm -rf "$home"' EXIT
export GNUPGHOME="$home"
chmod 700 "$home"

printf '%s\n' "$key" | gpg --batch --quiet --import 2>/dev/null || fail "gpg could not import ORG_GRADLE_PROJECT_signingKey. Check that the whole armored block was copied into the secret"

# Fingerprints of the keys that have secret material. A "#" in field 15 marks a stub without it: --export-secret-subkeys
# leaves one for the primary key, which is what the setup stores.
mapfile -t ids < <(gpg --batch --list-secret-keys --with-colons --with-subkey-fingerprint \
  | awk -F: '/^(sec|ssb):/ {want = ($15 != "#"); next} /^fpr:/ && want {print $10; want=0}')
[ "${#ids[@]}" -gt 0 ] || fail "The key was imported but holds no secret key material"

echo "Secret keys in ORG_GRADLE_PROJECT_signingKey (valid values for signingKeyId are the last 8 or 16 characters):"
for id in "${ids[@]}"; do
  echo "  ...${id: -16}   short id ${id: -8}"
done

[ -n "$key_id" ] || fail "The ORG_GRADLE_PROJECT_signingKeyId secret is empty or not set. Set it to the last 8 characters of the signing subkey's fingerprint, one of the values listed above"
upper="${key_id^^}"
upper="${upper#0X}"
found=false
for id in "${ids[@]}"; do
  case "$id" in *"$upper") found=true ;; esac
done
$found || fail "ORG_GRADLE_PROJECT_signingKeyId does not match any key above. It must be the last 8 characters of the signing subkey's fingerprint"

if [ -z "$password" ]; then
  echo "::notice::ORG_GRADLE_PROJECT_signingPassword is empty, so the key is expected to have no passphrase"
fi

if ! echo test | gpg --batch --pinentry-mode loopback --passphrase "$password" --local-user "$key_id" --armor --detach-sign >/dev/null 2>&1; then
  fail "The key could not sign a test string. Most likely ORG_GRADLE_PROJECT_signingPassword is wrong"
fi
echo "The signing key loads and signs."
