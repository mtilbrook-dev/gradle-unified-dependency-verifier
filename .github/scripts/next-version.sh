#!/usr/bin/env bash
# Prints the version that follows the last release.
#   next-version.sh <last release tag or empty> <major|minor|patch>
# With no release yet the answer is 0.1.0, whatever the bump.
set -euo pipefail
last="${1:-}"
bump="${2:-minor}"
if [ -z "$last" ]; then
  echo "0.1.0"
  exit 0
fi
IFS=. read -r major minor patch <<< "${last#v}"
case "$bump" in
  major) echo "$((major + 1)).0.0" ;;
  patch) echo "$major.$minor.$((patch + 1))" ;;
  minor) echo "$major.$((minor + 1)).0" ;;
  *) echo "Unknown bump: $bump" >&2; exit 1 ;;
esac
