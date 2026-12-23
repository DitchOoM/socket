#!/usr/bin/env bash
#
# The Rust version is named in ONE place, rust-toolchain.toml, and nothing else names another: no workflow or action installs Rust except
# through .github/actions/rust-toolchain (the one exception: the fuzz setup's nightly for cargo-fuzz sanitizers, of the day quic-quiche/fuzz/native/nightly-toolchain.txt names, nothing
# it builds is published), none says `stable` or a version of its own, cargo-ndk is installed at a pinned version, the
# native cache key script reads the pin, and the Gradle build reads it and refuses another rustc.
set -uo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
cd "$root"
fail=0
bad() { echo "FAIL: $1"; fail=1; }
ok() { echo "ok   $1"; }

pin="$(sed -n 's/^[[:space:]]*channel[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' rust-toolchain.toml)"
case "$pin" in
  [0-9]*.[0-9]*.[0-9]*) ok "rust-toolchain.toml pins an exact version ($pin)" ;;
  *) bad "rust-toolchain.toml channel '$pin' is not an exact x.y.z version (not stable/beta/nightly, not x.y)" ;;
esac

direct="$(grep -rn "dtolnay/rust-toolchain\|rustup default\|rustup toolchain install\|rustup update\|rustup override" .github --include='*.yaml' --include='*.yml' | grep -v '^\.github/actions/rust-toolchain/' | grep -vF 'rustup toolchain install "$(cat quic-quiche/fuzz/native/nightly-toolchain.txt)"' | grep -v '^[^:]*:[0-9]*:[[:space:]]*#' || true)"
[ -z "$direct" ] && ok "only .github/actions/rust-toolchain installs Rust" || bad "Rust installed outside the action: $direct"
grep -q "dtolnay/rust-toolchain" .github/actions/rust-toolchain/action.yml && ok "the action installs from the file's channel" || bad "the action does not use dtolnay/rust-toolchain"
grep -q 'toolchain: \${{ steps.pin.outputs.version }}' .github/actions/rust-toolchain/action.yml && ok "the action's toolchain input is the file's version" || bad "the action's toolchain is not the file's version"

bash .github/scripts/check-rust-targets.sh >"${TMPDIR:-/tmp}/rt.$$" 2>&1 && ok "$(cat "${TMPDIR:-/tmp}/rt.$$")" || bad "$(cat "${TMPDIR:-/tmp}/rt.$$")"
rm -f "${TMPDIR:-/tmp}/rt.$$"
# The action pinned by revision must have a `toolchain` input: run 50949337410 pinned a revision branch (1.100.0) that ignored it and installed 1.100.0.
case "$(grep -o 'dtolnay/rust-toolchain@[0-9a-f]*' .github/actions/rust-toolchain/action.yml)" in
  *@fb72c7dba8678c49f2203198a77b99871dcab9f6) bad "the action is pinned to the 1.100.0 revision branch, which ignores the toolchain input" ;;
  *) ok "the action is not pinned to a toolchain-baked revision branch" ;;
esac

floating="$(grep -rn "toolchain: *\(stable\|beta\|nightly\)\|cargo install cargo-ndk" .github --include='*.yaml' --include='*.yml' | grep -v -- "--version [0-9]" || true)"
[ -z "$floating" ] && ok "no floating toolchain, cargo-ndk always at a version" || bad "floating: $floating"

grep -q "rust-toolchain.toml" .github/scripts/quiche-native-inputs.sh && grep -q "rust-pin" .github/scripts/quiche-native-inputs.sh && ok "the native cache key hashes the pin" || bad "quiche-native-inputs.sh does not hash rust-toolchain.toml"
grep -q "val pinnedRust" quic-quiche/build.gradle.kts && grep -q "rust-toolchain.toml pins" quic-quiche/build.gradle.kts && ok "quic-quiche/build.gradle.kts reads the pin and refuses another rustc" || bad "quic-quiche/build.gradle.kts does not enforce the pin"

# every job that uses the action has checked the repository out first (the action reads the file)
for f in .github/workflows/*.yaml; do
  awk -v F="$f" '/^  [a-zA-Z0-9_-]+:[[:space:]]*$/{job=$1; co=0} /actions\/checkout/{co=1} /uses: \.\/\.github\/actions\/rust-toolchain/{ if(!co) print F ": " job " line " NR " uses the Rust action before checkout" }' "$f"
done > "${TMPDIR:-/tmp}/rust-pin.$$"
if [ -s "${TMPDIR:-/tmp}/rust-pin.$$" ]; then bad "$(cat "${TMPDIR:-/tmp}/rust-pin.$$")"; else ok "every job checks out before it installs Rust"; fi
rm -f "${TMPDIR:-/tmp}/rust-pin.$$"
grep -qxE 'nightly-20[0-9]{2}-[0-9]{2}-[0-9]{2}' quic-quiche/fuzz/native/nightly-toolchain.txt && ! grep -q '"+nightly"' quic-quiche/build.gradle.kts && ok "the fuzz lanes use one day's nightly" || bad "the fuzz lanes' nightly floats"
[ "$fail" -eq 0 ] && echo "rust-pin: ok"
exit "$fail"
