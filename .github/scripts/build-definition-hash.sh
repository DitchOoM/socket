#!/usr/bin/env bash
# One hash of everything that defines how tasks are wired: the version catalog, gradle.properties, every build script and the wrapper, as
# git's index has them (path and blob). Reads no build output, so it answers at once and the same before and after a build.
set -euo pipefail
cd "${GITHUB_WORKSPACE:-.}"
listed="$(git ls-files -s -- gradle/libs.versions.toml gradle.properties '*.gradle.kts' gradle/wrapper/gradle-wrapper.properties)"
[ "$(wc -l <<<"$listed")" -ge 4 ] || { echo "build-definition-hash: git lists only '$listed'" >&2; exit 1; }
if command -v sha256sum >/dev/null; then sha256sum <<<"$listed"; else shasum -a 256 <<<"$listed"; fi | cut -d' ' -f1
