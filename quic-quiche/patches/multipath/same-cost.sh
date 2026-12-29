#!/usr/bin/env bash
# With multipath not offered, a packet costs what it costs without the patches of this folder: same-cost.c runs two connections in memory on two
# static libraries, built as ours ship, one with the folder and one without, and the instructions of a packet are compared, for sending and
# for receiving apart, in four kinds of traffic. Instructions, not time: the same library counted twice differs by less than 0.05 %.
#
#   same-cost.sh <empty work dir>
#   same-cost.sh --judge <counts>     judges lines "<without|with> <traffic> <send|receive> <instructions a packet>" only
#
# Red above 1.5 % in any of the eight. What is known to stay is 0.4 to 0.7 % on arm64 and 0 to 1.3 % on x86-64, the most for sending one tiny packet. A function of a packet's way that calls itself, that
# has a second caller, or that has a call where it had none is how it grew to 5 to 10 % once: see 0209-multipath-off-costs-nothing.patch.
#
# On Linux callgrind counts (packages valgrind and libclang-dev). On a Mac the kernel does, a little less evenly: enough to look, and not judged.
set -euo pipefail
limit=1.5

judge() { # <counts>
  awk -v limit="$limit" '
    { cost[$1, $2, $3] = $4; seen[$2 " " $3] }
    END {
      for (what in seen) {
        split(what, part, " "); n++
        old = cost["without", part[1], part[2]]; new = cost["with", part[1], part[2]]
        if (old < 1000 || new < 1000) { printf "FAIL: %s: nothing was counted (%s, %s)\n", what, old, new; bad = 1; continue }
        more = 100 * (new / old - 1)
        printf "%s: %-14s %9.1f without, %9.1f with: %+.2f %%\n", (more > limit ? "FAIL" : "ok"), what, old, new, more
        if (more > limit) bad = 1
      }
      if (n != 8) { printf "FAIL: %d of 8 costs were counted\n", n; bad = 1 }
      exit bad
    }' "$1"
}

if [ "${1:-}" = --judge ]; then
  judge "${2:?usage: same-cost.sh --judge <counts>}"
  exit
fi

here="$(cd "$(dirname "$0")" && pwd)"
patches="$(dirname "$here")"
repo="$(cd "$patches/../.." && pwd)"
work="${1:?usage: same-cost.sh <empty work dir>}"
mkdir -p "$work"
work="$(cd "$work" && pwd)"
version="$(sed -nE 's/^quiche[[:space:]]*=[[:space:]]*"([^"]+)".*/\1/p' "$repo/gradle/libs.versions.toml" | head -1)"
first="$(sed -nE 's/^(multipath\/[^ ]+).*/\1/p' "$patches/series" | head -1)"
[ -n "$first" ] || { echo "the series has no patch of this folder" >&2; exit 2; }
mac=false
case "$(uname -s)" in
  Darwin) mac=true ;;
  *) command -v valgrind >/dev/null || { echo "valgrind is needed" >&2; exit 2; } ;;
esac

: >"$work/counts"
for side in without with; do
  tree="$work/$side"
  [ -e "$tree" ] || git clone --quiet --depth 1 --branch "$version" https://github.com/cloudflare/quiche.git "$tree"
  git -C "$tree" checkout --quiet --force HEAD
  git -C "$tree" clean --quiet --force -d
  if [ "$side" = without ]; then "$patches/tools/apply.sh" "$tree" production --before "$first"; else "$patches/tools/apply.sh" "$tree" production; fi >"$work/$side.apply"
  cp "$repo/quic-quiche/cargo/Cargo.lock" "$tree/Cargo.lock"
  cp "$repo/rust-toolchain.toml" "$tree/rust-toolchain.toml"
  # quicheCargoProfile of quic-quiche/build.gradle.kts: with another one, other functions are inlined.
  (cd "$tree/quiche" && CARGO_TARGET_DIR="$work/target" CARGO_PROFILE_RELEASE_LTO=fat CARGO_PROFILE_RELEASE_PANIC=abort \
    cargo rustc --release --locked --lib --features ffi --crate-type staticlib) >"$work/$side.build" 2>&1 || { tail -40 "$work/$side.build"; exit 1; }
  if $mac; then libs=(-lc++ -lresolv -framework Security -framework CoreFoundation); else libs=(-lstdc++ -lm -lpthread -ldl); fi
  "${CC:-cc}" -O2 -g -I"$tree/quiche/include" "$here/same-cost.c" "$work/target/release/libquiche.a" -o "$work/$side.bin" "${libs[@]}" 2>"$work/$side.link" ||
    { tail -20 "$work/$side.link"; exit 1; }

  for run in "bulk 200" "duo 3000" "small 2000" "dgram 3000"; do
    read -r traffic rounds <<<"$run"
    for way in send receive; do
      out="$work/$side.$traffic.$way"
      if $mac; then
        (cd "$tree/quiche" && "$work/$side.bin" "$traffic" "$rounds" "$way") >"$out"
        each="$(sed -nE "s/.* $way ([0-9.]+) .*/\1/p" "$out")"
      else
        (cd "$tree/quiche" && valgrind --tool=callgrind --collect-atstart=no --callgrind-out-file="$out.callgrind" "$work/$side.bin" "$traffic" "$rounds" "$way") \
          >"$out" 2>"$out.err" || { tail -20 "$out.err"; exit 1; }
        each="$(awk -v packets="$(sed -nE 's/.*packets ([0-9]+) .*/\1/p' "$out")" '/^(summary|totals):/ { total = $2 } END { print total / packets }' "$out.callgrind")"
      fi
      echo "$side $traffic $way $each" >>"$work/counts"
    done
  done
done

if $mac; then
  judge "$work/counts" || true
  echo "on a Mac this is not judged"
  exit
fi
judge "$work/counts"
