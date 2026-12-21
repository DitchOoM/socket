#!/usr/bin/env bash
#
# Tests for scripts/alien-run.sh's copies of the tree on the Linux box, against a fake box (a directory under a
# temp HOME, reached through a stub `ssh` that runs the command locally): a copy stays warm and is reused by the
# next run of its commit; only KEEP_COPIES unpinned copies stay, least recently used first out; a copy whose lock
# is held, or that --keep pinned, is never evicted (--unpin releases a pin); two runs of one commit at once use
# two copies; evidence and --artifact files come back on success, failure and interrupt; free space under the
# size guard evicts idle copies and then stops a run, naming the folder and its size, before it creates a copy.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../../../scripts/alien-run.sh"
tmp="$(mktemp -d)"
pass=0
fail=0
cleanup_pids=()
trap 'for p in ${cleanup_pids[@]+"${cleanup_pids[@]}"}; do kill "$p" 2>/dev/null; done; rm -rf "$tmp"' EXIT

check() { # <name> <condition-status>
  if [ "$2" -eq 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; echo "$OUT"; fail=$((fail + 1)); fi
}

bin="$tmp/bin" box="$tmp/box" mac="$tmp/mac"
mkdir -p "$bin" "$box" "$mac"
# ssh: <options> <host> <command>: the command runs here, as the box (its own HOME).
cat > "$bin/ssh" <<STUB
#!/usr/bin/env bash
while [ \$# -gt 0 ]; do case "\$1" in -o|-p|-i|-l|-F) shift 2 ;; -*) shift ;; *) break ;; esac; done
shift
cd "$box" && HOME="$box" exec bash -c "\$*"
STUB
# flock -n <fd>: for a Mac without util-linux flock.
command -v flock >/dev/null || cat > "$bin/flock" <<'STUB'
#!/usr/bin/env python3
import fcntl, sys
fd = int(sys.argv[-1])
try:
    fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
except OSError:
    sys.exit(1)
STUB
chmod +x "$bin"/*
export PATH="$bin:$PATH"

# The box: what scripts/prepush.sh's first run installs.
R="$box/prepush"
mkdir -p "$R/jdks/21/bin" "$R/certs"
touch "$R/jdks/21/bin/java" "$R/certs/.generated" "$R/certs/ca.crt" "$R/run-tests.init.gradle"
chmod +x "$R/jdks/21/bin/java"

# The commit: a repo whose gradlew acts on the words in its arguments.
src="$tmp/src"
mkdir -p "$src/mod" && git -C "$src" init -q
cat > "$src/gradlew" <<'GRADLEW'
#!/usr/bin/env bash
mkdir -p mod/build/test-results/jvmTest
for arg in "$@"; do
  case "$arg" in
    ok) echo built > mod/out.bin ;;
    fail) echo '<testsuite/>' > mod/build/test-results/jvmTest/TEST-x.xml; echo built > mod/out.bin; exit 1 ;;
    wait) echo "$(ps -o ppid= -p $$ | tr -d ' ')" > "$MARKS/$$"
      echo '<testsuite/>' > mod/build/test-results/jvmTest/TEST-w.xml
      while [ ! -e "$MARKS/release" ]; do sleep 0.2; done ;;
  esac
done
GRADLEW
chmod +x "$src/gradlew"
echo x > "$src/mod/file"
echo build/ > "$src/.gitignore"
git -C "$src" add -A && git -C "$src" -c user.name=t -c user.email=t@t commit -q -m c
sha=$(git -C "$src" rev-parse HEAD)
short=${sha:0:12}
export MARKS="$tmp/marks"
mkdir -p "$MARKS"

run() { # <alien-run args...>: sets OUT and RC; the Mac side's HOME is its own
  RC=0
  OUT=$(cd "$src" && HOME="$mac" PREPUSH_HOST=fakebox bash "$script" "$@" 2>&1) || RC=$?
}
all_copies() { find "$R/run" -mindepth 1 -maxdepth 1 -name '????????????-*' ! -name '*.lock' ! -name '*.pin' 2>/dev/null | wc -l | tr -d ' '; }
copies_of() { find "$R/run" -mindepth 1 -maxdepth 1 -name "${1:0:12}-*" ! -name '*.lock' ! -name '*.pin' 2>/dev/null | wc -l | tr -d ' '; }
copy_of() { find "$R/run" -mindepth 1 -maxdepth 1 -name "${1:0:12}-*" ! -name '*.lock' ! -name '*.pin' 2>/dev/null | head -1; }
new_commit() { echo "$1" > "$src/mod/file"; git -C "$src" -c user.name=t -c user.email=t@t commit -qam "$1"; git -C "$src" rev-parse HEAD; }
wait_for() { local i; for i in $(seq 1 150); do eval "$1" && return 0; sleep 0.2; done; return 1; }

run "$sha" -- ok
[ "$RC" -eq 0 ] && [ "$(copies_of "$sha")" = 1 ]; check "success: exit 0 and the copy stays warm" $?
[ "$(find "$R/run-out" -mindepth 1 | wc -l | tr -d ' ')" = 0 ]; check "success: the run's own run-out folder is gone" $?
[ -s "$R/run-size" ]; check "the copy's size is recorded for the next run's guard" $?

copy=$(copy_of "$sha")
mkdir -p "$copy/mod/build" && echo warm > "$copy/mod/build/warm"
run "$sha" -- ok
[ "$RC" -eq 0 ] && grep -q "reusing warm copy $copy" <<<"$OUT" && [ "$(copies_of "$sha")" = 1 ] && [ "$(cat "$copy/mod/build/warm")" = warm ]
check "reuse: the next run of that commit uses the same copy, build outputs intact" $?

run "$sha" -- fail
evid=$(ls -d "$mac"/git/socket-ci-evidence/alien-run-"$short"-* | head -1)
[ "$RC" -eq 1 ] && [ -e "$evid/mod/build/test-results/jvmTest/TEST-x.xml" ] && [ "$(copies_of "$sha")" = 1 ]
check "failure: exit status kept, test reports came back, the copy stays" $?

run --artifact "mod/out.bin=$tmp/got.bin" "$sha" -- ok
[ "$RC" -eq 0 ] && [ "$(cat "$tmp/got.bin" 2>/dev/null)" = built ]
check "--artifact: the file came back" $?

# LRU: KEEP_COPIES=2, three commits.
export ALIEN_RUN_KEEP_COPIES=2
rm -rf "${R:?}/run/"*
s1=$(new_commit one); s2=$(new_commit two); s3=$(new_commit three); s4=$(new_commit four)
run "$s1" -- ok; sleep 1; run "$s2" -- ok; sleep 1
[ "$(all_copies)" = 2 ]; check "lru: two commits, two copies" $?
run "$s3" -- ok; sleep 1
[ "$(all_copies)" = 2 ] && [ "$(copies_of "$s1")" = 0 ] && [ "$(copies_of "$s2")" = 1 ] && [ "$(copies_of "$s3")" = 1 ]
check "lru: a third commit evicts the least recently used (the first)" $?
run "$s2" -- ok; sleep 1   # touches s2, so s3 is now the oldest
run "$s4" -- ok
[ "$(copies_of "$s3")" = 0 ] && [ "$(copies_of "$s2")" = 1 ] && [ "$(copies_of "$s4")" = 1 ]
check "lru: reuse refreshes a copy, so the unused one goes" $?

# A held lock is never evicted: s2's copy is busy, older than the rest, and the limit is 1.
export ALIEN_RUN_KEEP_COPIES=1
rm -rf "$MARKS" && mkdir -p "$MARKS"
( cd "$src" && HOME="$mac" PREPUSH_HOST=fakebox bash "$script" "$s2" -- wait > "$tmp/h.out" 2>&1; echo $? > "$tmp/h.rc" ) &
cleanup_pids+=($!)
wait_for '[ "$(ls "$MARKS" | wc -l | tr -d " ")" = 1 ]'; check "held: a run is live in its copy" $?
run "$s3" -- ok; sleep 1
run "$s4" -- ok
OUT=$(ls "$R/run")
[ "$(copies_of "$s2")" = 1 ] && [ "$(all_copies)" -le 2 ]; check "held: a copy whose lock is held is never evicted, though over the limit" $?
touch "$MARKS/release"
wait_for '[ -e "$tmp/h.rc" ]'
[ "$(cat "$tmp/h.rc")" = 0 ]; check "held: the live run was not disturbed" $?

# Same commit twice at once: two copies.
rm -rf "$MARKS" "${R:?}/run/"* && mkdir -p "$MARKS" "$tmp/c"
export ALIEN_RUN_KEEP_COPIES=4
for n in 1 2; do
  ( cd "$src" && HOME="$mac" PREPUSH_HOST=fakebox bash "$script" "$s1" -- wait > "$tmp/c/$n.out" 2>&1; echo $? > "$tmp/c/$n.rc" ) &
  cleanup_pids+=($!)
done
wait_for '[ "$(ls "$MARKS" | wc -l | tr -d " ")" = 2 ]'; check "concurrent: both runs started" $?
[ "$(copies_of "$s1")" = 2 ]; check "concurrent: the busy copy is not shared; the second run made its own" $?
touch "$MARKS/release"
wait_for '[ -e "$tmp/c/1.rc" ] && [ -e "$tmp/c/2.rc" ]'
OUT=$(cat "$tmp/c/1.out" "$tmp/c/2.out")
[ "$(cat "$tmp/c/1.rc")" = 0 ] && [ "$(cat "$tmp/c/2.rc")" = 0 ] && [ "$(copies_of "$s1")" = 2 ]
check "concurrent: both finished green, neither clobbered the other, both stay (within the limit)" $?

# Pin: --keep survives the limit; --unpin releases it.
rm -rf "$MARKS" "${R:?}/run/"*
export ALIEN_RUN_KEEP_COPIES=1
run --keep "$s1" -- ok; sleep 1
pinned=$(copy_of "$s1")
[ -e "$pinned.pin" ] && grep -q 'pinned' <<<"$OUT"; check "pin: --keep pins the copy and says so" $?
run "$s2" -- ok; sleep 1; run "$s3" -- ok
[ "$(copies_of "$s1")" = 1 ] && [ "$(copies_of "$s2")" = 0 ] && [ "$(copies_of "$s3")" = 1 ]
check "pin: a pinned copy is never evicted and does not count toward the limit" $?
run --unpin "$s1" -- ok; sleep 1
[ ! -e "$pinned.pin" ]; check "pin: --unpin removes the pin" $?
run "$s4" -- ok
[ "$(copies_of "$s1")" = 0 ] && [ "$(copies_of "$s4")" = 1 ]; check "pin: once unpinned, the copy is evicted like any other" $?

# Interrupt: SIGTERM to the box's script mid-Gradle.
export ALIEN_RUN_KEEP_COPIES=4
rm -rf "$MARKS" && mkdir -p "$MARKS"
( cd "$src" && HOME="$mac" PREPUSH_HOST=fakebox bash "$script" "$s2" -- wait > "$tmp/int.out" 2>&1; echo $? > "$tmp/int.rc" ) &
cleanup_pids+=($!)
wait_for '[ "$(ls "$MARKS" | wc -l | tr -d " ")" = 1 ]'; check "interrupt: gradle started on the box" $?
kill -TERM "$(cat "$MARKS"/[0-9]*)"
wait_for '[ -e "$tmp/int.rc" ]'; check "interrupt: the run ended" $?
OUT=$(cat "$tmp/int.out")
[ "$(cat "$tmp/int.rc")" != 0 ] && ls -d "$mac"/git/socket-ci-evidence/alien-run-"${s2:0:12}"-*/mod/build/test-results/jvmTest/TEST-w.xml > /dev/null 2>&1
check "interrupt: non-zero exit and the evidence came back" $?
touch "$MARKS/release"; run "$s2" -- ok
grep -q 'reusing warm copy' <<<"$OUT"; check "interrupt: its lock was released, the copy is reusable" $?

# Free space: idle copies go first, then the guard stops the run.
rm -rf "$MARKS" "${R:?}/run/"*
run "$s1" -- ok; sleep 1; run "$s2" -- ok; sleep 1
mkdir -p "$R/run/legacysha1234"
echo 400000000 > "$R/run-size"
ALIEN_RUN_FREE_BYTES=1000000000 run "$s3" -- ok
[ "$RC" -eq 2 ] && grep -q "only .* free where $R/run lives" <<<"$OUT" && grep -q 'last copy (0.4 GiB) = 1.1 GiB' <<<"$OUT" && grep -q "$R/run holds" <<<"$OUT" &&
  [ "$(all_copies)" = 0 ] && [ -d "$R/run/legacysha1234" ]
check "size guard: idle copies evicted, then it fails naming the folder and its size; nothing created, legacy folder untouched" $?
ALIEN_RUN_FREE_BYTES=1300000000 run "$s3" -- ok
[ "$RC" -eq 0 ] && [ "$(copies_of "$s3")" = 1 ]; check "size guard: at or over 3x the last copy, the run goes ahead" $?

echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
