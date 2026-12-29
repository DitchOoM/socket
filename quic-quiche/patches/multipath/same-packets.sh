#!/usr/bin/env bash
# With multipath not offered, quiche sends the same packets with the patches of this folder as without them: same-packets.rs runs handshakes, 0-RTT,
# transfers with loss, a key update, a move to another address and both kinds of close on two trees and prints every packet.
#
#   same-packets.sh <empty work dir>
#
# The trees are those of the simulation library, whose clock and draws can be set. What this does not see is the encryption, which the
# feature `fuzzing` leaves out: the nonce of path 0 has tests of its own.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
patches="$(dirname "$here")"
repo="$(cd "$patches/../.." && pwd)"
work="${1:?usage: same-packets.sh <empty work dir>}"
mkdir -p "$work"
work="$(cd "$work" && pwd)"
version="$(sed -nE 's/^quiche[[:space:]]*=[[:space:]]*"([^"]+)".*/\1/p' "$repo/gradle/libs.versions.toml" | head -1)"
first="$(sed -nE 's/^(multipath\/[^ ]+).*/\1/p' "$patches/series" | head -1)"
[ -n "$first" ] || { echo "the series has no patch of this folder" >&2; exit 2; }

for side in without with; do
  tree="$work/$side"
  [ -e "$tree" ] || git clone --quiet --depth 1 --branch "$version" https://github.com/cloudflare/quiche.git "$tree"
  git -C "$tree" checkout --quiet --force HEAD
  git -C "$tree" clean --quiet --force -d
  if [ "$side" = without ]; then "$patches/tools/apply.sh" "$tree" sim --before "$first"; else "$patches/tools/apply.sh" "$tree" sim; fi >"$work/$side.apply"
  cp "$repo/quic-quiche/cargo/Cargo.lock" "$tree/Cargo.lock"
  cp "$repo/rust-toolchain.toml" "$tree/rust-toolchain.toml"
  cp "$here/same-packets.rs" "$tree/quiche/src/same_packets.rs"
  printf '\n#[cfg(test)]\nmod same_packets;\n' >>"$tree/quiche/src/lib.rs"
  (cd "$tree/quiche" && CARGO_TARGET_DIR="$work/target" RUSTFLAGS="--cfg socket_sim --check-cfg=cfg(socket_sim)" \
    cargo test --locked --lib --features fuzzing same_packets -- --exact same_packets::same_packets --nocapture) \
    >"$work/$side.out" 2>"$work/$side.err" || { tail -40 "$work/$side.err" "$work/$side.out"; exit 1; }
  sed -nE 's/^.*(PKT )/\1/p' "$work/$side.out" >"$work/$side.packets"
done

packets="$(grep -c '^PKT [cs]' "$work/without.packets")"
[ "$packets" -gt 1000 ] || { echo "FAIL: only $packets packets: nothing was compared"; exit 1; }
if ! cmp -s "$work/without.packets" "$work/with.packets"; then
  echo "FAIL: the packets differ, first here:"
  diff "$work/without.packets" "$work/with.packets" | head -40
  exit 1
fi
echo "OK: $packets packets, each the same with and without the multipath patches"
