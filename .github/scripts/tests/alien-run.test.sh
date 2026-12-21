#!/usr/bin/env bash
#
# Tests for scripts/alien-run.sh's housekeeping on the Linux box, against a fake box (a directory under a temp
# HOME, reached through a stub `ssh` that runs the command locally): the run's copy of the tree is removed when
# the run ends on success, failure and interrupt, but not with --keep; the evidence and --artifact files come
# back first; two runs of one commit do not share or remove each other's copy; an old orphaned copy is swept;
# and the size guard stops a run, naming the folder and its size, before it creates a copy.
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
git -C "$src" add -A && git -C "$src" -c user.name=t -c user.email=t@t commit -q -m c
sha=$(git -C "$src" rev-parse HEAD)
short=${sha:0:12}
export MARKS="$tmp/marks"
mkdir -p "$MARKS"

run() { # <alien-run args...>: sets OUT and RC; the Mac side's HOME is its own
  RC=0
  OUT=$(cd "$src" && HOME="$mac" PREPUSH_HOST=fakebox bash "$script" "$@" 2>&1) || RC=$?
}
copies() { find "$R/run" -mindepth 1 -maxdepth 1 -name "$short-*" ! -name '*.lock' 2>/dev/null | wc -l | tr -d ' '; }
locks() { find "$R/run" -mindepth 1 -maxdepth 1 -name "$short-*.lock" 2>/dev/null | wc -l | tr -d ' '; }
wait_for() { local i; for i in $(seq 1 150); do eval "$1" && return 0; sleep 0.2; done; return 1; }

run "$sha" -- ok
[ "$RC" -eq 0 ] && [ "$(copies)" = 0 ] && [ "$(locks)" = 0 ]; check "success: exit 0 and the copy and its lock are gone" $?
[ "$(find "$R/run-out" -mindepth 1 | wc -l | tr -d ' ')" = 0 ]; check "success: the run's own run-out folder is gone too" $?
[ -s "$R/run-size" ]; check "the copy's size is recorded for the next run's guard" $?

run "$sha" -- fail
evid=$(ls -d "$mac"/git/socket-ci-evidence/alien-run-"$short"-* | head -1)
[ "$RC" -eq 1 ] && [ "$(copies)" = 0 ] && [ -e "$evid/mod/build/test-results/jvmTest/TEST-x.xml" ]
check "failure: exit status kept, test reports came back, the copy is gone" $?

run --artifact "mod/out.bin=$tmp/got.bin" "$sha" -- ok
[ "$RC" -eq 0 ] && [ "$(cat "$tmp/got.bin" 2>/dev/null)" = built ] && [ "$(copies)" = 0 ]
check "--artifact: the file came back before the copy was removed" $?

run --keep "$sha" -- ok
[ "$RC" -eq 0 ] && [ "$(copies)" = 1 ] && grep -q 'kept .*--keep' <<<"$OUT" && [ -e "$(find "$R/run" -maxdepth 1 -name "$short-*" ! -name '*.lock')/mod/file" ]
check "--keep: the copy stays, with its path printed" $?
rm -rf "${R:?}/run/$short-"* # only the copy this test just kept

# Interrupt: the box's script gets SIGTERM mid-Gradle.
rm -rf "$MARKS" && mkdir -p "$MARKS"
( cd "$src" && HOME="$mac" PREPUSH_HOST=fakebox bash "$script" "$sha" -- wait > "$tmp/int.out" 2>&1; echo $? > "$tmp/int.rc" ) &
cleanup_pids+=($!)
wait_for '[ "$(ls "$MARKS" | wc -l | tr -d " ")" = 1 ]'; check "interrupt: gradle started on the box" $?
[ "$(copies)" = 1 ]; check "interrupt: the copy exists while the run is live" $?
kill -TERM "$(cat "$MARKS"/[0-9]*)"
wait_for '[ -e "$tmp/int.rc" ]'; check "interrupt: the run ended" $?
OUT=$(cat "$tmp/int.out")
[ "$(cat "$tmp/int.rc")" != 0 ] && [ "$(copies)" = 0 ] && [ "$(locks)" = 0 ]; check "interrupt: non-zero exit and the copy is gone" $?
ls -d "$mac"/git/socket-ci-evidence/alien-run-"$short"-*/mod/build/test-results/jvmTest/TEST-w.xml > /dev/null 2>&1; check "interrupt: the evidence came back first" $?

# Two runs of the same commit at once.
rm -rf "$MARKS" && mkdir -p "$MARKS" "$tmp/c"
for n in 1 2; do
  ( cd "$src" && HOME="$mac" PREPUSH_HOST=fakebox bash "$script" "$sha" -- wait > "$tmp/c/$n.out" 2>&1; echo $? > "$tmp/c/$n.rc" ) &
  cleanup_pids+=($!)
done
wait_for '[ "$(ls "$MARKS" | wc -l | tr -d " ")" = 2 ]'; check "concurrent: both runs started" $?
[ "$(copies)" = 2 ]; check "concurrent: each run has its own copy" $?
touch "$MARKS/release"
wait_for '[ -e "$tmp/c/1.rc" ] && [ -e "$tmp/c/2.rc" ]'
OUT=$(cat "$tmp/c/1.out" "$tmp/c/2.out")
[ "$(cat "$tmp/c/1.rc")" = 0 ] && [ "$(cat "$tmp/c/2.rc")" = 0 ] && [ "$(copies)" = 0 ]
check "concurrent: both finished green and neither clobbered the other" $?

# An old orphan (its run was killed outright) goes; an older-style bare folder, and a fresh orphan, stay.
orph="$R/run/aaaaaaaaaaaa-20200101T000000Z-1"
fresh="$R/run/bbbbbbbbbbbb-20991231T000000Z-1"
mkdir -p "$orph" "$fresh" "$R/run/legacysha1234"
touch "$orph.lock" "$fresh.lock" "$R/run/legacysha1234.lock"
touch -t 202001010000 "$orph.lock"
run "$sha" -- ok
[ ! -e "$orph" ] && [ ! -e "$orph.lock" ] && [ -d "$fresh" ] && [ -d "$R/run/legacysha1234" ]
check "orphan sweep: only an old per-run copy with a free lock goes" $?
rm -rf "$fresh" "$fresh.lock" "$R/run/legacysha1234" "$R/run/legacysha1234.lock"

# Size guard.
echo 400000000 > "$R/run-size"
mkdir -p "$R/run/other-folder"
ALIEN_RUN_FREE_BYTES=1000000000 run "$sha" -- ok
[ "$RC" -eq 2 ] && grep -q "only .* free where $R/run lives" <<<"$OUT" && grep -q 'last copy (0.4 GiB) = 1.1 GiB' <<<"$OUT" && grep -q "$R/run holds" <<<"$OUT" && [ "$(copies)" = 0 ]
check "size guard: under 3x the last copy, fails naming the folder and its size, creates nothing" $?
ALIEN_RUN_FREE_BYTES=1300000000 run "$sha" -- ok
[ "$RC" -eq 0 ]; check "size guard: at or over 3x the last copy, the run goes ahead" $?

echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
