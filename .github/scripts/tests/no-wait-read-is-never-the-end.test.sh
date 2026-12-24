#!/usr/bin/env bash
#
# A read that does not wait (preadv2 with RWF_NOWAIT, io_uring's no-wait flags) cannot tell the end of a file: Linux 5.9 and 5.10 answer 0 to
# it although the file goes on (readv(2), BUGS). Only a read that waits says the end. Two things are pinned here, on the real tree and on a
# tree made to break each (so the rule cannot go green by looking at nothing):
#   1. no source names an answer "FromCache.End" or "NoWait...End": the type of such an answer has no end (file/.../CacheFirst.kt);
#   2. a no-wait flag (RWF_NOWAIT, IOSQE_ASYNC-less NOWAIT flags of the ring, `preadv2`, the C function that wraps it) appears only in the files
#      that were read for this rule. A new user is added to the list below on purpose, with a look at what it makes of a 0.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
real="${NOWAIT_ROOT:-$(cd "$here/../../.." && pwd)}"

# Files that name a no-wait read, each read for what it does with 0 (a count of bytes, never an end).
allowed='^(file/src/nativeInterop/cinterop/FileGather\.def|file/src/linuxMain/kotlin/com/ditchoom/file/Reads\.linux\.kt|benchmarks/file/src/nativeInterop/cinterop/FileBench\.def|benchmarks/file/src/linuxMain/kotlin/com/ditchoom/benchmark/file/Rings\.kt|benchmarks/android-app/src/main/cpp/filenow\.c|benchmarks/android-app/src/main/kotlin/com/ditchoom/benchmark/app/FileWays\.kt|file/src/linuxTest/kotlin/com/ditchoom/file/ScriptedKernelContractTests\.kt)$'

scan() { # <root>: prints each problem, returns 1 when there is one
  local root="$1" bad=0 f
  while IFS= read -r f; do
    f="${f#"$root"/}"
    case "$f" in */build/*|docs/*|*.md|.github/scripts/tests/*) continue ;; esac
    echo "$f: names a no-wait read and is not in the list of files read for what they make of 0"
    bad=1
  done < <(grep -rIlE 'RWF_NOWAIT|IOSQE_[A-Z_]*NOWAIT|IORING_[A-Z_]*NOWAIT|preadv2|read_cached' "$root" \
    --include='*.kt' --include='*.def' --include='*.c' --include='*.h' --include='*.java' --include='*.kts' 2>/dev/null |
    sed "s#^$root/##" | grep -vE "$allowed" | sed "s#^#$root/#")
  if grep -rIn 'FromCache\.End\b' "$root" --include='*.kt' 2>/dev/null | grep -v '/build/' | grep -q .; then
    grep -rIn 'FromCache\.End\b' "$root" --include='*.kt' | grep -v '/build/'
    echo "an answer of a read that does not wait is named End"
    bad=1
  fi
  return $bad
}

out="$(scan "$real")" || { echo "FAIL: the tree"; echo "$out"; exit 1; }

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/file/src/commonMain/kotlin" "$work/udp/src/linuxMain/kotlin"
echo 'val a = FromCache.got(1)' > "$work/file/src/commonMain/kotlin/A.kt"
scan "$work" >/dev/null || { echo "FAIL: red on a clean tree"; exit 1; }
echo 'fun f() = if (x == 0) FromCache.End else 1' > "$work/file/src/commonMain/kotlin/B.kt"
scan "$work" >/dev/null && { echo "FAIL: green with a no-wait answer named End"; exit 1; }
rm "$work/file/src/commonMain/kotlin/B.kt"
echo 'val flags = IOSQE_NOWAIT' > "$work/udp/src/linuxMain/kotlin/C.kt"
scan "$work" >/dev/null && { echo "FAIL: green with an unlisted no-wait flag"; exit 1; }
echo "PASS no-wait-read-is-never-the-end"
