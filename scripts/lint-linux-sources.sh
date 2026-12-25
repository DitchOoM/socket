#!/usr/bin/env bash
# ktlint (the version and rules the build pins, .editorconfig) over every linux* and mingw* source set, which `./gradlew ktlintCheck` never reads on
# a Mac. Same task gate-snapshot.sh puts first on a Mac; this is the way to ask it without a gate. Run it before a push that touches linuxMain.
set -euo pipefail
cd "$(dirname "$0")/.."
if [ "$(uname -s)" != Darwin ]; then exec ./gradlew ktlintCheck --no-scan "$@"; fi
exec ./gradlew --init-script scripts/gate-lint-linux.init.gradle ktlintLinuxMingwCheck --no-scan --no-watch-fs -q "$@"
