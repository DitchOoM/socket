#!/usr/bin/env bash
#
# Every Rust target the build or a workflow names is in rust-toolchain.toml's `targets`, so the pinned toolchain brings the standard
# library for it on every host (a new target cannot be forgotten: this fails). Also the reverse: a listed target nothing names is stale.
# Usage: check-rust-targets.sh [<repo root>]
set -uo pipefail
root="${1:-$(cd "$(dirname "$0")/../.." && pwd)}"
cd "$root" || exit 2
triple='(aarch64|x86_64|armv7|i686)-(apple-(darwin|ios|ios-sim)|unknown-linux-gnu|pc-windows-gnu|linux-android(eabi)?)'
listed="$(tr -d '\n' < rust-toolchain.toml | sed -n 's/.*targets[[:space:]]*=[[:space:]]*\[\([^]]*\)\].*/\1/p' | tr -d '" ' | tr ',' '\n' | sed '/^$/d' | sort -u)"
[ -n "$listed" ] || { echo "FAIL: rust-toolchain.toml has no targets list"; exit 1; }
used="$( { cat quic-quiche/build.gradle.kts; cat .github/workflows/*.yaml .github/actions/*/action.yml; } | grep -oE "${triple}[A-Za-z0-9_-]*" | grep -xE "$triple" | sort -u)"
missing="$(comm -13 <(echo "$listed") <(echo "$used"))"
stale="$(comm -23 <(echo "$listed") <(echo "$used"))"
rc=0
[ -z "$missing" ] || { echo "FAIL: named by the build or a workflow, absent from rust-toolchain.toml targets:"; echo "$missing" | sed 's/^/  /'; rc=1; }
[ -z "$stale" ] || { echo "FAIL: in rust-toolchain.toml targets but named nowhere (remove it, or the build that needs it is missing):"; echo "$stale" | sed 's/^/  /'; rc=1; }
[ "$rc" -ne 0 ] || echo "ok: rust-toolchain.toml targets = the $(echo "$listed" | wc -l | tr -d ' ') targets the build and workflows name"
exit "$rc"
