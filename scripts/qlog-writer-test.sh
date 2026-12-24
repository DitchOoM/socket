#!/usr/bin/env bash
# Runs the tests of the qlog writer (quiche/src/socket_qlog.rs, which quic-quiche/patches/0084-qlog-off-the-loop.patch adds): two threads
# over memory shared without a lock, a file on a full disk, the cap, the sync.
#
#     scripts/qlog-writer-test.sh          # rustc --test, some seconds
#     scripts/qlog-writer-test.sh --miri   # the same ring under Miri: undefined behaviour, data races and lost wake-ups, in 64 orders
#
# The file uses only the standard library, so it is compiled alone, taken from the patch: no quiche clone, no BoringSSL. Miri comes with a
# nightly toolchain (rustup toolchain install nightly --profile minimal -c miri -c rust-src).
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
work="$(mktemp -d "${TMPDIR:-/tmp}/qlog-writer.XXXXXX")"
trap 'rm -r -- "${work:?}"' EXIT
# The ceiling keeps git from taking the folder for a part of a repository around it, where it would apply nothing and say so to nobody.
(cd "$work" && GIT_CEILING_DIRECTORIES="$(dirname "$work")" git apply --include=quiche/src/socket_qlog.rs "$root/quic-quiche/patches/0084-qlog-off-the-loop.patch")
source="$work/quiche/src/socket_qlog.rs"
[ -s "$source" ] || { echo "FAIL qlog-writer: the patch adds no quiche/src/socket_qlog.rs" >&2; exit 1; }
cd "$root" # rust-toolchain.toml names the version here
if [ "${1:-}" = "--miri" ]; then
    mkdir -p "$work/ring/src"
    cp "$source" "$work/ring/src/lib.rs"
    printf '[package]\nname = "ring"\nversion = "0.0.0"\nedition = "2021"\n[workspace]\n' > "$work/ring/Cargo.toml"
    cd "$work/ring"
    cargo +nightly miri test --lib
    MIRIFLAGS="-Zmiri-many-seeds=0..64" cargo +nightly miri test --lib -- though_nothing another_writes
    exit 0
fi
rustc --edition 2021 --test -O "$source" -o "$work/tests"
out="$("$work/tests" 2>&1)" || { echo "$out"; echo "FAIL qlog-writer" >&2; exit 1; }
echo "$out"
echo "$out" | grep -Eq '^test result: ok\. [1-9][0-9]* passed' || { echo "FAIL qlog-writer: no test ran" >&2; exit 1; }
