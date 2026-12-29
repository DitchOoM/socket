#!/usr/bin/env bash
# Fuzzes the frames of RFC 10069 on a patched quiche tree with cargo-fuzz (nightly Rust), under AddressSanitizer:
#
#   run.sh <patched quiche tree> <seconds> [path_frames|path_states]
#
# path_frames: any bytes as the frames of a server's packets. path_states: packets on any path and from any address, what an application asks for,
# and time, in any order, for a server and for a client.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
tree="$(cd "$1" && pwd)"
target="${3:-path_frames}"
cp "$here/$target.rs" "$tree/fuzz/src/$target.rs"
echo 7 >"$tree/fuzz/src/offer"
grep -q "\"$target\"" "$tree/fuzz/Cargo.toml" || printf '\n[[bin]]\nname = "%s"\npath = "src/%s.rs"\n' "$target" "$target" >>"$tree/fuzz/Cargo.toml"
# The clock of the thread, which the library keeps to itself.
grep -q socket_fuzz_clock "$tree/quiche/src/lib.rs" ||
  printf '\npub fn socket_fuzz_clock(nanos: u64) {\n    set_virtual_time_nanos(nanos);\n}\n' >>"$tree/quiche/src/lib.rs"
# One valid frame of each type to begin with.
seeds="$tree/fuzz/corpus/$target"
mkdir -p "$seeds"
printf '\x3e\x00\x00\x00\x00\x00' >"$seeds/path_ack"
printf '\x3f\x00\x00\x00\x00\x00\x00\x00\x00' >"$seeds/path_ack_ecn"
printf '\x7e\x75\x01\x00' >"$seeds/path_abandon"
printf '\x7e\x76\x01\x00' >"$seeds/path_status_backup"
printf '\x7e\x77\x01\x00' >"$seeds/path_status_available"
printf '\x7e\x78\x01\x00\x00\x100123456789abcdef0123456789abcdef' >"$seeds/path_new_connection_id"
printf '\x7e\x79\x00\x00' >"$seeds/path_retire_connection_id"
printf '\x7e\x7a\x07' >"$seeds/max_path_id"
printf '\x7e\x7b\x00' >"$seeds/paths_blocked"
printf '\x7e\x7c\x01\x00' >"$seeds/path_cids_blocked"
if [ "$target" = path_states ]; then
  # A path opened, one that carries, one that ends, and time between them.
  printf '\x00\x00\x06\x09\x1a\x01\x02\x03\x04\x05\x06\x07\x08\x0a\x01\x0b\x06\x0f\x00\x00\x01\x04\x7e\x75\x01\x00\x0f\x00' >"$seeds/server"
  printf '\x01\x07\x05\x00\x06\x09\x1a\x01\x02\x03\x04\x05\x06\x07\x08\x0f\x00\x0c\x0b\x08\x01\x0f\x00' >"$seeds/client"
fi
cd "$tree"
cargo +nightly fuzz run "$target" -- -dict="$here/path_frames.dict" -max_total_time="$2" -timeout=20 -max_len=2000
