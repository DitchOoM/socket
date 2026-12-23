#!/usr/bin/env bash
#
# Tests for scripts/gate-snapshot.sh against a tiny fake repo with a stub ./gradlew: a green run, a red run whose
# evidence (test results, core-flight bundles, crash logs, the Gradle log) comes back, a TERM that still cleans up,
# the same-sha lock (a second gate of one commit waits, another commit runs at once), the live tree left exactly as
# it was while dirty, --keep and --remove, the disk guard (stub df), refusing to remove outside the snapshot root,
# --sweep of old leftovers, and the remote mode (--host) through stub ssh/scp that map the host to a temp dir.
# shellcheck disable=SC2010,SC2012,SC2143,SC2154,SC2337
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../../../scripts/gate-snapshot.sh"
tmp="$(cd "$(mktemp -d)" && pwd -P)"
pass=0
fail=0
bg_pids=()
trap 'for p in ${bg_pids[@]+"${bg_pids[@]}"}; do kill "$p" 2>/dev/null; done; rm -rf "$tmp"' EXIT

check() { # <name> <status>
  if [ "$2" -eq 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; echo "$OUT"; fail=$((fail + 1)); fi
}
has() { printf '%s' "$OUT" | grep -q -- "$1"; }
# A gate's stdout goes through a fifo the test holds open read-write, so the test can block on a line the script
# itself prints (readiness) instead of guessing with sleeps or polling files; nothing is lost if the script writes first.
# The hang stub writes "ready <sha>" to the GW_READY fifo once it is blocked, so the test also knows Gradle is up.
# fifo_open <n> <path>: opens fd <n>.   await <n> <text>: reads lines from fd <n> until one contains <text>; fails after 60 s without a line.
fifo_open() { mkfifo "$2"; eval "exec $1<>\"\$2\""; }
await() { local line; while IFS= read -r -t 60 -u "$1" line; do case "$line" in *"$2"*) return 0 ;; esac; done; return 1; }

bin="$tmp/bin" root="$tmp/root" logs="$tmp/logs" rroot="$tmp/rroot" rhome="$tmp/rhome"
mkdir -p "$bin" "$root" "$logs" "$rroot" "$rhome/git"

cat > "$bin/df" <<'STUB'
#!/usr/bin/env bash
echo "Filesystem 1024-blocks Used Available Capacity Mounted"
echo "/dev/x 999999999 1 ${DF_FREE_KB:-999999999} 1% /"
STUB
# ssh <host> <command>: runs the command here as the "remote" (its own HOME).
cat > "$bin/ssh" <<STUB
#!/usr/bin/env bash
while [ \$# -gt 0 ]; do case "\$1" in -o|-p|-i|-l|-F) shift 2 ;; -*) shift ;; *) break ;; esac; done
shift
HOME="$rhome" exec bash -c "\$*"
STUB
# scp [-q] <src> <host:dst>
cat > "$bin/scp" <<'STUB'
#!/usr/bin/env bash
args=()
for a in "$@"; do case "$a" in -q) ;; *) args+=("${a#*:}") ;; esac; done
[ -z "${SCP_LOG:-}" ] || wc -c < "${args[0]}" | tr -d ' ' >> "$SCP_LOG"
cp "${args[0]}" "${args[1]}"
STUB
# The machine's load (scripts/gate-load.sh) is a number the test sets: a line of $tmp/load a reading, the last one again and again.
echo "idle=90 ci=0 need=25" > "$tmp/load"
cat > "$bin/fake-load" <<STUB
#!/usr/bin/env bash
head -1 "$tmp/load"
echo x >> "$tmp/readings"
[ "\$(wc -l < "$tmp/load")" -le 1 ] || { tail -n +2 "$tmp/load" > "$tmp/load.\$\$"; mv "$tmp/load.\$\$" "$tmp/load"; }
STUB
chmod +x "$bin"/*
export PATH="$bin:$PATH" GATE_LOAD="$bin/fake-load" GATE_ROOM_POLL=0.1 GATE_START_GAP_S=0

# The fake repo: a stub gradlew whose behaviour the environment picks.
repo="$tmp/fake"
mkdir -p "$repo"
git -C "$repo" init -q -b main
git -C "$repo" config user.email t@example.com
git -C "$repo" config user.name t
cat > "$repo/gradlew" <<'STUB'
#!/usr/bin/env bash
echo "$PWD" > "${GW_OUT:?}/pwd"
printf '%s\n' "$@" > "$GW_OUT/args"
ps -o nice= -p $$ | tr -d ' ' > "$GW_OUT/nice"
echo started > "$GW_OUT/started-$(git rev-parse --short=12 HEAD)"
mkdir -p build/test-results/jvmTest build/core-flight/b1 build/reports/problems
echo "<testsuite/>" > build/test-results/jvmTest/r.xml
echo bundle > build/core-flight/b1/flight.txt
echo problems > build/reports/problems/problems-report.html
if [ "${GW_MODE:-ok}" = fail ]; then
  echo crash > hs_err_pid42.log
  echo "BUILD FAILED"
  exit 3
fi
if [ "${GW_MODE:-ok}" = hang ]; then
  # Blocks until the test writes one line to the release fifo (the test holds it open read-write, so no EOF).
  echo "start $(git rev-parse --short=12 HEAD)" >> "$GW_OUT/events"
  echo "ready $(git rev-parse --short=12 HEAD)" > "${GW_READY:?}"
  read -r _ < "${GW_RELEASE:?}"
  echo "end $(git rev-parse --short=12 HEAD)" >> "$GW_OUT/events"
fi
if [ "${GW_MODE:-ok}" = watchdog ]; then
  # What a hung build prints: two stack dumps and then nothing. A child names this checkout in its command line (a test worker).
  bash -c 'sleep 300' "$PWD/worker" &
  echo $! > "$GW_OUT/worker.pid"
  # Two daemons that appear during the run and are no children of the client: this build's, and one of another gate.
  # Like real ones they do not hold the client's output open, for the gate reads it to its end: the redirection stands around the whole
  # background group, or the shell that waits in it keeps the output.
  ( bash -c 'echo $$ > "$1"; sleep 300; :' org.gradle.launcher.daemon.bootstrap.GradleDaemon "$GW_OUT/own-daemon.pid" < /dev/null > /dev/null 2>&1 & )
  ( { cd "$GW_OUT" && exec bash -c 'echo $$ > "$1"; sleep 300; :' org.gradle.launcher.daemon.bootstrap.GradleDaemon "$GW_OUT/other-daemon.pid"; } < /dev/null > /dev/null 2>&1 & )
  echo "NO-PROGRESS WATCHDOG: :t:jvmTest quiet for 600 s"
  echo "NO-PROGRESS WATCHDOG: :t:jvmTest quiet for 1200 s"
  sleep 300
fi
if [ "${GW_MODE:-ok}" = chatty ]; then
  # Two stack dumps, then output keeps coming: not a hang.
  echo "NO-PROGRESS WATCHDOG: :t:jvmTest quiet for 600 s"
  echo "NO-PROGRESS WATCHDOG: :t:jvmTest quiet for 1200 s"
  for i in 1 2 3 4 5 6; do echo "line $i"; sleep 1; done
fi
[ -z "${GW_TASK_LINE:-}" ] || echo "$GW_TASK_LINE"
echo "BUILD SUCCESSFUL"
STUB
chmod +x "$repo/gradlew"
echo one > "$repo/a.txt"
git -C "$repo" add -A
git -C "$repo" commit -q -m one
sha1="$(git -C "$repo" rev-parse HEAD)"
echo two > "$repo/a.txt"
git -C "$repo" commit -q -am two
sha2="$(git -C "$repo" rev-parse HEAD)"
s1="${sha1:0:12}" s2="${sha2:0:12}"
out="$tmp/out"
mkdir -p "$out"

export GATE_SNAPSHOT_HOST=local GATE_SNAPSHOT_ROOT="$root" GATE_SNAPSHOT_REMOTE_ROOT="$rroot" GW_OUT="$out" GATE_SNAPSHOT_MIN_GB=20
gate() { bash "$script" --repo "$repo" "$@" 2>&1; }

# --- success
OUT="$(gate --log "$logs/ok" "$sha2" -- :sans-io:jvmTest)"; rc=$?
check "success: exit 0 and a PASS summary line" "$([ "$rc" -eq 0 ] && has "result=PASS" && has "commit=$s2" && has "log=$logs/ok" && echo 0 || echo 1)"
check "success: ran in a snapshot, not the live repo" "$([ "$(cat "$out/pwd")" != "$repo" ] && case "$(cat "$out/pwd")" in "$root"/fake-*) true ;; *) false ;; esac && echo 0 || echo 1)"
check "success: default flags added, task passed" "$(grep -qx -- --build-cache "$out/args" && ! grep -qx -- --no-build-cache "$out/args" && grep -qx -- --init-script "$out/args" && grep -q 'gate-build-cache.init.gradle$' "$out/args" && grep -qx -- --no-scan "$out/args" && grep -qx -- --no-watch-fs "$out/args" && grep -qx -- --max-workers=4 "$out/args" && grep -qx -- -Dorg.gradle.daemon.idletimeout=600000 "$out/args" && grep -qx :sans-io:jvmTest "$out/args" && echo 0 || echo 1)"
check "success: evidence copied even when green" "$([ -f "$logs/ok/evidence/build/test-results/jvmTest/r.xml" ] && [ -f "$logs/ok/gradle.log" ] && echo 0 || echo 1)"
check "success: checkout removed, nothing left behind" "$([ -z "$(ls "$root" | grep -v '^\.')" ] && ! git -C "$repo" worktree list | grep -q gate-snapshots && has "left behind: 0 worktrees, 0 bundles" && echo 0 || echo 1)"

# --- the Linux/mingw sources are linted on a Mac (the ktlint plugin registers no task for them there), first in the gate
if [ "$(uname -s)" = Darwin ]; then
  OUT="$(gate --log "$logs/lintlinux" "$sha2" -- :sans-io:jvmTest)"
  check "on a Mac the gate runs ktlintLinuxMingwCheck, and before the caller's tasks" "$(grep -qx ktlintLinuxMingwCheck "$out/args" && [ "$(grep -nx ktlintLinuxMingwCheck "$out/args" | cut -d: -f1)" -lt "$(grep -nx :sans-io:jvmTest "$out/args" | cut -d: -f1)" ] && grep -q 'gate-lint-linux.init.gradle$' "$out/args" && echo 0 || echo 1)"
  OUT="$(gate --log "$logs/lintlinux-named" "$sha2" -- ktlintLinuxMingwCheck)"
  check "naming ktlintLinuxMingwCheck yourself still sends its init script (and runs it once)" "$(grep -q 'gate-lint-linux.init.gradle$' "$out/args" && [ "$(grep -cx ktlintLinuxMingwCheck "$out/args")" = 1 ] && echo 0 || echo 1)"
  OUT="$(GATE_LINT_LINUX=off gate --log "$logs/lintlinux-off" "$sha2" -- :sans-io:jvmTest)"
  check "GATE_LINT_LINUX=off leaves it out" "$(! grep -qx ktlintLinuxMingwCheck "$out/args" && echo 0 || echo 1)"
fi

# --- options already present are not doubled
OUT="$(gate --log "$logs/opt" "$sha2" -- --build-cache --max-workers=2 :x:test)"
check "caller's --build-cache and --max-workers kept" "$(! grep -qx -- --no-build-cache "$out/args" && grep -qx -- --max-workers=2 "$out/args" && ! grep -qx -- --max-workers=4 "$out/args" && echo 0 || echo 1)"

OUT="$(GATE_LINT_LINUX=off GATE_SNAPSHOT_BUILD_CACHE=off gate --log "$logs/nocache" "$sha2" -- :x:test)"
check "GATE_SNAPSHOT_BUILD_CACHE=off: --no-build-cache and no init script" "$(grep -qx -- --no-build-cache "$out/args" && ! grep -qx -- --init-script "$out/args" && echo 0 || echo 1)"
OUT="$(GATE_LINT_LINUX=off gate --log "$logs/nocache2" "$sha2" -- --no-build-cache :x:test)"
check "caller's --no-build-cache kept, no init script, no --build-cache" "$(grep -qx -- --no-build-cache "$out/args" && ! grep -qx -- --build-cache "$out/args" && ! grep -qx -- --init-script "$out/args" && echo 0 || echo 1)"

# --- the build cache must never hand over a verdict
OUT="$(GW_TASK_LINE='> Task :x:compileKotlinJvm FROM-CACHE' gate --log "$logs/c1" "$sha2" -- :x:test)"; rc=$?
check "a compile task FROM-CACHE is fine" "$([ "$rc" -eq 0 ] && echo 0 || echo 1)"
for t in :x:jvmTest :x:macosArm64Test :x:jvmAllocationC1Test :x:ktlintCheck :x:checkKotlinAbi :x:runKtlintCheckOverKotlinScripts; do
  OUT="$(GW_TASK_LINE="> Task $t FROM-CACHE" gate --log "$logs/c2" "$sha2" -- :x:test)"; rc=$?
  check "$t FROM-CACHE fails the gate" "$([ "$rc" -ne 0 ] && has 'GUARD FAILED' && echo 0 || echo 1)"
done

# --- failure
OUT="$(GW_MODE=fail gate --log "$logs/red" "$sha2" -- :sans-io:jvmTest)"; rc=$?
check "failure: Gradle's status is the exit status" "$([ "$rc" -eq 3 ] && has "result=FAIL(3)" && echo 0 || echo 1)"
check "failure: reports, core-flight, problems and hs_err copied" "$([ -f "$logs/red/evidence/build/test-results/jvmTest/r.xml" ] && [ -f "$logs/red/evidence/build/core-flight/b1/flight.txt" ] && [ -f "$logs/red/evidence/build/reports/problems/problems-report.html" ] && [ -f "$logs/red/evidence/hs_err_pid42.log" ] && grep -q "BUILD FAILED" "$logs/red/gradle.log" && echo 0 || echo 1)"
check "failure: checkout still removed" "$([ -z "$(ls "$root" | grep -v '^\.')" ] && echo 0 || echo 1)"

# --- TERM mid-run: signalled only after the script printed that it recorded Gradle's pid
rm -f "$out"/started-* "$out/events"
fifo_open 5 "$tmp/term.fifo"; fifo_open 7 "$tmp/term.release"; fifo_open 3 "$tmp/term.ready"
GW_MODE=hang GW_READY="$tmp/term.ready" GW_RELEASE="$tmp/term.release" bash "$script" --repo "$repo" --log "$logs/term" "$sha2" -- :t > "$tmp/term.fifo" 2>&1 &
tp=$!; bg_pids+=("$tp")
await 5 "gradle running"; await 3 "ready $s2"
kill -TERM "$tp"; wait "$tp"; rc=$?; OUT="exit $rc"
check "TERM: exit 143, summary, evidence, checkout gone" "$([ "$rc" -eq 143 ] && [ -f "$logs/term/evidence/build/test-results/jvmTest/r.xml" ] && [ -z "$(ls "$root" | grep -v '^\.')" ] && ! git -C "$repo" worktree list | grep -q gate-snapshots && echo 0 || echo 1)"
OUT="$(cat "$logs/term/gradle.log")"
check "TERM: the summary says FAIL(143)" "$(await 5 "result=FAIL(143)" && echo 0 || echo 1)"
exec 3>&- 5>&- 7>&-

# --- hang cut-off: two stack dumps and then silence ends the run as FAIL(hang), keeps the evidence, stops its own processes
rm -f "$out"/started-* "$out/events" "$out/worker.pid"
t0=$(date +%s)
OUT="$(GW_MODE=watchdog GATE_HANG_GRACE_S=3 GATE_HANG_POLL_S=1 bash "$script" --repo "$repo" --log "$logs/hang" "$sha2" -- :t 2>&1)"; rc=$?
took=$(( $(date +%s) - t0 ))
check "hang: exit 124 and the summary says FAIL(hang)" "$([ "$rc" -eq 124 ] && has "result=FAIL(hang)" && has "HANG: the build took stacks" && echo 0 || echo 1)"
check "hang: ended within 60 s, evidence kept, checkout gone" "$([ "$took" -lt 60 ] && [ -f "$logs/hang/evidence/build/test-results/jvmTest/r.xml" ] && [ -z "$(ls "$root" | grep -v '^\.')" ] && echo 0 || echo 1)"
wp="$(cat "$out/worker.pid" 2>/dev/null)"
check "hang: its own worker process was stopped" "$([ -n "$wp" ] && ! kill -0 "$wp" 2>/dev/null && echo 0 || echo 1)"
od="$(cat "$out/own-daemon.pid" 2>/dev/null)"; xd="$(cat "$out/other-daemon.pid" 2>/dev/null)"
check "hang: the daemon that works in its checkout was stopped" "$([ -n "$od" ] && ! kill -0 "$od" 2>/dev/null && echo 0 || echo 1)"
check "hang: a daemon of another gate, started meanwhile, lives on" "$([ -n "$xd" ] && kill -0 "$xd" 2>/dev/null && echo 0 || echo 1)"
[ -z "$xd" ] || kill "$xd" 2>/dev/null || true
# --- two stack dumps but the build keeps printing: not a hang
OUT="$(GW_MODE=chatty GATE_HANG_GRACE_S=3 GATE_HANG_POLL_S=1 bash "$script" --repo "$repo" --log "$logs/chatty" "$sha2" -- :t 2>&1)"; rc=$?
check "chatty: a build that keeps printing after the stack dumps passes" "$([ "$rc" -eq 0 ] && has "result=PASS" && echo 0 || echo 1)"

# --- same-sha lock, different sha in parallel. Waiting is observed from the script's own "waiting" line; exclusion
# from the order of the stub's start/end events (a second start of one commit never comes before the first end).
rm -f "$out"/started-* "$out/events"
fifo_open 5 "$tmp/l1.fifo"; fifo_open 6 "$tmp/l2.fifo"; fifo_open 4 "$tmp/l3.fifo"; fifo_open 7 "$tmp/rel.fifo"; fifo_open 3 "$tmp/ready.fifo"
export GW_READY="$tmp/ready.fifo"
GW_MODE=hang GW_RELEASE="$tmp/rel.fifo" bash "$script" --repo "$repo" --log "$logs/l1" "$sha2" -- :a > "$tmp/l1.fifo" 2>&1 &
p1=$!; bg_pids+=("$p1")
await 5 "gradle running"; await 3 "ready $s2"
GW_MODE=hang GW_RELEASE="$tmp/rel.fifo" bash "$script" --repo "$repo" --log "$logs/l2" "$sha2" -- :b > "$tmp/l2.fifo" 2>&1 &
p2=$!; bg_pids+=("$p2")
GW_MODE=hang GW_RELEASE="$tmp/rel.fifo" bash "$script" --repo "$repo" --log "$logs/l3" "$sha1" -- :c > "$tmp/l3.fifo" 2>&1 &
p3=$!; bg_pids+=("$p3")
await 6 "waiting for its lock"
await 4 "gradle running"; await 3 "ready $s1"
OUT="same sha waited, other commit ran"
check "same sha waits while another commit runs at once" "$(grep -qx "start $s1" "$out/events" && [ "$(grep -cx "start $s2" "$out/events")" = 1 ] && echo 0 || echo 1)"
printf 'go\ngo\ngo\n' >&7
wait "$p1"; r1=$?; wait "$p2"; r2=$?; wait "$p3"; r3=$?
OUT="$(cat "$out/events")"
check "locked gates all finish green once released" "$([ "$r1$r2$r3" = 000 ] && [ "$(grep -cx "start $s2" "$out/events")" = 2 ] && echo 0 || echo 1)"
check "the same commit's two runs never overlapped" "$([ "$(grep -x "start $s2\|end $s2" "$out/events" | tr '\n' ',')" = "start $s2,end $s2,start $s2,end $s2," ] && echo 0 || echo 1)"
exec 3>&- 4>&- 5>&- 6>&- 7>&-; unset GW_READY

# --- live tree untouched while dirty
echo dirty >> "$repo/a.txt"
echo staged > "$repo/staged.txt"; git -C "$repo" add staged.txt
echo untracked > "$repo/untracked.txt"
before="$(git -C "$repo" status --porcelain=v1; git -C "$repo" rev-parse HEAD; git -C "$repo" branch -a; git -C "$repo" ls-files -s; cat "$repo/a.txt" "$repo/untracked.txt"; git -C "$repo" worktree list)"
OUT="$(gate --log "$logs/dirty" "$sha1" -- :t)"; rc=$?
after="$(git -C "$repo" status --porcelain=v1; git -C "$repo" rev-parse HEAD; git -C "$repo" branch -a; git -C "$repo" ls-files -s; cat "$repo/a.txt" "$repo/untracked.txt"; git -C "$repo" worktree list)"
check "dirty live tree, index, branches unchanged; the snapshot was the commit" "$([ "$rc" -eq 0 ] && [ "$before" = "$after" ] && [ ! -e "$repo/build" ] && echo 0 || echo 1)"
git -C "$repo" reset -q; rm -f "$repo/staged.txt" "$repo/untracked.txt"; git -C "$repo" checkout -q -- a.txt

# --- --keep and --remove
OUT="$(gate --keep --log "$logs/keep" "$sha2" -- :t)"; rc=$?
kept="$(ls -d "$root"/fake-"$s2"-* 2>/dev/null | head -1)"
check "--keep leaves the checkout (and says so)" "$([ "$rc" -eq 0 ] && [ -f "$kept/gradlew" ] && has "kept $kept" && has "left behind: 1 worktrees" && echo 0 || echo 1)"
OUT="$(bash "$script" --repo "$repo" --remove "$kept" 2>&1)"; rc=$?
check "--remove drops a kept checkout and prunes" "$([ "$rc" -eq 0 ] && [ ! -e "$kept" ] && ! git -C "$repo" worktree list | grep -q gate-snapshots && echo 0 || echo 1)"

# --- disk guard
OUT="$(DF_FREE_KB=$((5 * 1024 * 1024)) gate --log "$logs/disk" "$sha2" -- :t)"; rc=$?
check "disk guard refuses under the minimum, says why, creates nothing" "$([ "$rc" -eq 2 ] && has "only 5 GB free" && has "at least 20 GB" && [ -z "$(ls "$root" | grep -v '^\.')" ] && echo 0 || echo 1)"

# --- never remove outside the root
mkdir -p "$tmp/outside/fake-$s2-20261221-101010-1" "$root/not-ours"
OUT="$(bash "$script" --repo "$repo" --remove "$tmp/outside/fake-$s2-20261221-101010-1" 2>&1)"; rc=$?
check "refuses a path outside the snapshot root" "$([ "$rc" -eq 3 ] && has "refusing" && [ -d "$tmp/outside/fake-$s2-20261221-101010-1" ] && echo 0 || echo 1)"
OUT="$(bash "$script" --repo "$repo" --remove "$root/not-ours" 2>&1)"; rc=$?
check "refuses a folder under the root that is not a snapshot name" "$([ "$rc" -eq 3 ] && [ -d "$root/not-ours" ] && echo 0 || echo 1)"
OUT="$(bash "$script" --repo "$repo" --remove "$root/.." 2>&1)"; rc=$?
check "refuses the root's parent" "$([ "$rc" -eq 3 ] && echo 0 || echo 1)"
rmdir "$root/not-ours"

# --- sweep: old leftovers go, young ones stay
old="$root/fake-aaaaaaaaaaaa-20260101-000000-1" young="$root/fake-bbbbbbbbbbbb-20261221-000000-2"
mkdir -p "$old" "$young" "$root/.transfer/fake-cccccccccccc-20260101-000000-3"
touch -t 202601010000 "$old" "$root/.transfer/fake-cccccccccccc-20260101-000000-3"
OUT="$(bash "$script" --repo "$repo" --sweep 2>&1)"; rc=$?
check "--sweep removes old leftovers only" "$([ "$rc" -eq 0 ] && [ ! -e "$old" ] && [ ! -e "$root/.transfer/fake-cccccccccccc-20260101-000000-3" ] && [ -d "$young" ] && echo 0 || echo 1)"
rmdir "$young"

# --- remote mode: the host is a second clone that lacks the newest commit
git clone -q "$repo" "$rhome/git/fake"
git -C "$repo" commit -q --allow-empty -m unpushed
sha3="$(git -C "$repo" rev-parse HEAD)"; s3="${sha3:0:12}"
OUT="$(gate --host fakehost --log "$logs/remote" "$sha3" -- :sans-io:jvmTest)"; rc=$?
check "remote: unpushed commit gated, PASS summary names host and both df lines" "$([ "$rc" -eq 0 ] && has "host=fakehost" && has "commit=$s3" && has "result=PASS" && has 'host-df-before="' && has 'host-df-after="' && echo 0 || echo 1)"
check "remote: evidence came back to --log" "$([ -f "$logs/remote/evidence/build/test-results/jvmTest/r.xml" ] && [ -f "$logs/remote/gradle.log" ] && echo 0 || echo 1)"
check "remote: ran under the remote root with slots/idle timeout; all cleaned up" "$(case "$(cat "$out/pwd")" in "$rroot"/fake-*) true ;; *) false ;; esac && grep -qx -- -Dorg.gradle.daemon.idletimeout=600000 "$out/args" && [ -z "$(ls "$rroot" | grep -v '^\.')" ] && [ -z "$(ls "$rroot/.transfer")" ] && has "left behind: 0 worktrees, 0 bundles" && echo 0 || echo 1)"
check "remote: host's existing worktrees and branches untouched" "$([ "$(git -C "$rhome/git/fake" worktree list | wc -l | tr -d ' ')" = 1 ] && [ "$(git -C "$rhome/git/fake" rev-parse HEAD)" = "$sha2" ] && echo 0 || echo 1)"
OUT="$(GW_MODE=fail gate --host fakehost --log "$logs/remote-red" "$sha3" -- :t)"; rc=$?
check "remote: red run returns Gradle's status with evidence" "$([ "$rc" -eq 3 ] && [ -f "$logs/remote-red/evidence/hs_err_pid42.log" ] && echo 0 || echo 1)"
OUT="$(gate --host fakehost --log "$logs/remote-b" "$sha3" -- :js:jsBrowserTest)"; rc=$?
check "remote: Browser tasks refused" "$([ "$rc" -eq 2 ] && has "no browser" && echo 0 || echo 1)"
OUT="$(gate --host fakehost --remote-repo "$tmp/nope" --log "$logs/remote-n" "$sha3" -- :t)"; rc=$?
check "remote: a host without the clone is refused" "$([ "$rc" -eq 2 ] && echo 0 || echo 1)"
OUT="$(bash "$script" --repo "$repo" --host fakehost --sweep 2>&1)"; rc=$?
check "remote: --sweep runs on the host" "$([ "$rc" -eq 0 ] && echo 0 || echo 1)"

# --- remote object transfer: only tips the host has are excluded; completeness, not the commit alone, decides
pk="$tmp/r2/pk"
mkdir -p "$pk"
git -C "$pk" init -q -b main
git -C "$pk" config user.email t@example.com
git -C "$pk" config user.name t
cp "$repo/gradlew" "$pk/gradlew"
head -c 300000 /dev/urandom > "$pk/big1.bin"
git -C "$pk" add -A; git -C "$pk" commit -q -m c1
echo two > "$pk/small.txt"; git -C "$pk" add -A; git -C "$pk" commit -q -m c2
c2="$(git -C "$pk" rev-parse HEAD)"
git clone -q "$pk" "$rhome/git/pk"
git -C "$pk" update-ref refs/remotes/origin/main "$c2"
hostcomplete() { [ -z "$(git -C "$rhome/git/pk" rev-list --objects --missing=print "$1" 2>&1 | grep -v '^[0-9a-f]\{40\}')" ] && git -C "$rhome/git/pk" cat-file -e "$1^{commit}"; }

# the normal fast path still sends a thin pack (the 300 KB blob the host has is not resent)
echo three > "$pk/small.txt"; git -C "$pk" commit -q -am c3
c3="$(git -C "$pk" rev-parse HEAD)"
rm -f "$tmp/scp.log"
OUT="$(SCP_LOG="$tmp/scp.log" bash "$script" --repo "$pk" --host fakehost --log "$logs/pk-fast" "$c3" -- :t 2>&1)"; rc=$?
check "remote objects: fast path sends a thin pack and passes" "$([ "$rc" -eq 0 ] && has "result=PASS" && ! has "full history" && [ "$(head -1 "$tmp/scp.log")" -lt 50000 ] && hostcomplete "$c3" && echo 0 || echo 1)"

# the host lacks one of our remote-tracking tips (and a big blob only that tip has)
git -C "$pk" checkout -q -b side
head -c 300000 /dev/urandom > "$pk/big2.bin"; git -C "$pk" add -A; git -C "$pk" commit -q -m side
git -C "$pk" update-ref refs/remotes/origin/side HEAD
echo four > "$pk/small.txt"; git -C "$pk" commit -q -am c4
c4="$(git -C "$pk" rev-parse HEAD)"
OUT="$(bash "$script" --repo "$pk" --host fakehost --log "$logs/pk-tips" "$c4" -- :t 2>&1)"; rc=$?
check "remote objects: host missing some remote tips still gets a complete commit" "$([ "$rc" -eq 0 ] && has "result=PASS" && ! has "sending the full history" && hostcomplete "$c4" && echo 0 || echo 1)"

# the host holds a half-imported commit: the commit object alone, no trees
echo five > "$pk/small.txt"; git -C "$pk" commit -q -am c5
c5="$(git -C "$pk" rev-parse HEAD)"
echo "$c5" | git -C "$pk" pack-objects --stdout | git -C "$rhome/git/pk" index-pack --stdin >/dev/null
check "setup: half-imported commit is present but incomplete" "$(git -C "$rhome/git/pk" cat-file -e "$c5^{commit}" && ! hostcomplete "$c5" && echo 0 || echo 1)"
OUT="$(bash "$script" --repo "$pk" --host fakehost --log "$logs/pk-half" "$c5" -- :t 2>&1)"; rc=$?
check "remote objects: a half-imported commit is completed, not skipped" "$([ "$rc" -eq 0 ] && has "result=PASS" && hostcomplete "$c5" && echo 0 || echo 1)"

# --- --host auto (the default): scripts/gate-host.sh chooses; the choice and its reason are printed
OUT="$(env -u GATE_SNAPSHOT_HOST GATE_HOSTS=local:2 bash "$script" --repo "$repo" --log "$logs/auto-local" "$sha2" -- :sans-io:jvmTest 2>&1)"; rc=$?
check "auto (default, no --host): chooses this Mac, says so, runs there" "$([ "$rc" -eq 0 ] && has 'auto chose local: least busy' && has 'result=PASS' && ! has 'host=' && echo 0 || echo 1)"
OUT="$(env -u GATE_SNAPSHOT_HOST GATE_SNAPSHOT_REMOTE_ROOT="$tmp/fake-remote-root" GATE_HOSTS=fakehost:2 bash "$script" --repo "$repo" --log "$logs/auto-remote" "$sha3" -- :sans-io:jvmTest 2>&1)"; rc=$?
check "auto: chooses the other host when it is the one with a free slot, runs the remote gate" "$([ "$rc" -eq 0 ] && has 'auto chose fakehost:' && has 'host=fakehost' && has 'result=PASS' && echo 0 || echo 1)"
OUT="$(env -u GATE_SNAPSHOT_HOST GATE_SNAPSHOT_REMOTE_ROOT="$tmp/fake-remote-root" GATE_HOSTS=fakehost:2 bash "$script" --repo "$repo" --host local --log "$logs/auto-forced" "$sha2" -- :sans-io:jvmTest 2>&1)"; rc=$?
check "--host local overrides the choice" "$([ "$rc" -eq 0 ] && ! has 'auto chose' && ! has 'host=fakehost' && echo 0 || echo 1)"
# --host alien takes the lane choice (gate-host, limited to that box); here the box's lanes cannot be probed (no flock), so it
# waits for a lane: the output must show gate-host asking about alien, and no plain remote copy of this Mac's paths. Bounded: 8 s.
env -u GATE_SNAPSHOT_HOST GATE_ALIEN_HOST=alien GATE_SNAPSHOT_SLOT_POLL=1 bash "$script" --repo "$repo" --host alien --log "$logs/alien-explicit" "$sha2" -- :sans-io:jvmTest >"$tmp/alien-explicit.out" 2>&1 &
alien_pid=$!
sleep 8; kill -KILL "$alien_pid" 2>/dev/null; wait "$alien_pid" 2>/dev/null
OUT="$(cat "$tmp/alien-explicit.out")"
check "--host alien asks gate-host for one of the box's lanes (no plain remote copy of this Mac's paths)" "$(has 'gate-host: alien' && ! has 'cannot copy the script' && ! has 'host=alien commit' && echo 0 || echo 1)"
OUT="$(env -u GATE_SNAPSHOT_HOST GATE_SNAPSHOT_REMOTE_ROOT="$tmp/fake-remote-root" GATE_HOSTS=fakehost:2 GATE_SNAPSHOT_HOST=auto bash "$script" --repo "$repo" --log "$logs/auto-env" "$sha3" -- :sans-io:jvmTest 2>&1)"; rc=$?
check "GATE_SNAPSHOT_HOST=auto is the same as the default" "$([ "$rc" -eq 0 ] && has 'auto chose fakehost:' && echo 0 || echo 1)"

# --- slots: every gate takes one, also with --host local and no GATE_SNAPSHOT_SLOTS
sroot="$tmp/sroot"; mkdir -p "$sroot/.locks"
slot_pids=()
hold_slot() { # <index>: holds a real slot lock
  python3 -c 'import fcntl,sys,time; f=open(sys.argv[1],"a"); fcntl.flock(f, fcntl.LOCK_EX); print("held", flush=True); time.sleep(300)' "$sroot/.locks/slot-$1.lock" >"$tmp/slot.$1" &
  slot_pids[$1]=$!; bg_pids+=($!)
  while ! grep -q held "$tmp/slot.$1" 2>/dev/null; do sleep 0.05; done
}
room_gate() { # <n> [env...]: starts a gate in the background whose output is read from fd <n>
  local n="$1"; shift
  fifo_open "$n" "$tmp/room-out.$n"
  env -u GATE_SNAPSHOT_SLOTS GATE_SNAPSHOT_ROOT="$sroot" GATE_SNAPSHOT_SLOT_POLL=0.2 "$@" bash "$script" --repo "$repo" --host local --log "$logs/room-$n" "$sha2" -- :t >"$tmp/room-out.$n" 2>&1 &
  gate_pid=$!; bg_pids+=("$gate_pid")
}
for i in 0 1 2 3 4 5 6 7; do hold_slot $i; done
room_gate 6
await 6 'all 8 gate slots busy; waiting'
check "slots: a gate that names no number waits while 8 gates run" "$?"
kill "${slot_pids[5]}"
await 6 'result=PASS' && wait "$gate_pid"
check "slots: it runs once one is free" "$?"
OUT="$(GATE_SNAPSHOT_SLOTS=0 gate --log "$logs/slots-0" "$sha2" -- :t)"; rc=$?
check "slots: 0 is refused, not waited for without end" "$([ "$rc" -eq 2 ] && has 'must be a number from 1' && echo 0 || echo 1)"

# --- room: measured before Gradle starts
readings() { wc -l < "$tmp/readings" | tr -d ' '; }
printf '%s\n' "idle=24 ci=0 need=25" "idle=60 ci=0 need=25" "idle=10 ci=0 need=25" "idle=? ci=0 need=25" "idle=25 ci=0 need=25" > "$tmp/load"; : > "$tmp/readings"
OUT="$(gate --log "$logs/room-low" "$sha2" -- :t)"; rc=$?
check "room: two good readings in a row are needed; one good among bad ones, or an unreadable one, is not enough" "$([ "$rc" -eq 0 ] && [ "$(readings)" -eq 6 ] && has 'no room on this machine: 24 % of the CPU is idle, a gate starts at 25 %; waiting' && echo 0 || echo 1)"
printf '%s\n' "idle=39 ci=1 need=40" "idle=40 ci=1 need=40" > "$tmp/load"
OUT="$(gate --log "$logs/room-ci" "$sha2" -- :t)"; rc=$?
check "room: another project's CI job is named as the reason" "$([ "$rc" -eq 0 ] && has 'starts at 40 % while a CI job of another project runs here' && echo 0 || echo 1)"
check "room: Gradle runs at nice 15 or more" "$([ "$(cat "$out/nice")" -ge 15 ] && echo 0 || echo 1)"
echo "idle=90 ci=0 need=25" > "$tmp/load"
room_gate 7 GATE_START_GAP_S=5
await 7 'result=PASS' && wait "$gate_pid"
start_at="$(date +%s)"
room_gate 8
await 8 'another gate is about to start or has just started; waiting'
check "room: a second gate waits after the first one started, though that one has ended" "$?"
await 8 'result=PASS' && wait "$gate_pid"
check "room: and then runs" "$([ $? -eq 0 ] && [ $(($(date +%s) - start_at)) -lt 60 ] && echo 0 || echo 1)"

# --- a Mac gate brings the Linux compile of its commit with it, when the box has a free lane
side="$tmp/side/scripts"; mkdir -p "$side"; cp "$(dirname "$script")"/gate-*.* "$(dirname "$script")/native-cache.sh" "$side/"
cat > "$side/gate-host.sh" <<STUB
#!/usr/bin/env bash
if [ "\${GATE_HOSTS:-}" = alien ]; then [ "\$(cat "$tmp/box")" = free ] || exit 3; echo "choice=alien-B why=free"; else echo "choice=local why=test"; fi
STUB
cat > "$side/alien-run.sh" <<STUB
#!/usr/bin/env bash
echo "\$*" >> "$tmp/box-runs"
echo \$\$ > "$tmp/box-pid"
case "\$(cat "$tmp/box-mode")" in
  red) echo "e: file:///x/linuxMain/A.kt:1:1 Argument type mismatch"; exit 1 ;;
  hang) sleep 60 & wait ;;
esac
STUB
chmod +x "$side"/*.sh
side_gate() { env -u GATE_SNAPSHOT_HOST -u GATE_HOSTS bash "$side/gate-snapshot.sh" --repo "$repo" --log "$1" "${@:2}" 2>&1; }
box_runs() { cat "$tmp/box-runs" 2>/dev/null | wc -l | tr -d ' '; }
echo busy > "$tmp/box"; echo green > "$tmp/box-mode"
OUT="$(side_gate "$logs/side-busy" "$sha2" -- :sans-io:jvmTest)"; rc=$?
check "linux compile: no free lane: the gate runs without it and says so" "$([ "$rc" -eq 0 ] && has 'linux compile: NOT RUN' && [ "$(box_runs)" = 0 ] && echo 0 || echo 1)"
echo free > "$tmp/box"
OUT="$(side_gate "$logs/side-lint" "$sha2" -- ktlintCheck)"; rc=$?
check "linux compile: not for a gate that only checks text" "$([ "$rc" -eq 0 ] && ! has 'linux compile' && [ "$(box_runs)" = 0 ] && echo 0 || echo 1)"
OUT="$(side_gate "$logs/side-local" --host local "$sha2" -- :sans-io:jvmTest)"; rc=$?
check "linux compile: not with --host local" "$([ "$rc" -eq 0 ] && ! has 'linux compile' && [ "$(box_runs)" = 0 ] && echo 0 || echo 1)"
echo red > "$tmp/box-mode"
OUT="$(side_gate "$logs/side-red" "$sha2" -- :sans-io:jvmTest)"; rc=$?
check "linux compile: red makes the gate red, with the compiler's line" "$([ "$rc" -eq 1 ] && has 'both: gate=PASS linux-compile=FAIL(1)' && has 'Argument type mismatch' && echo 0 || echo 1)"
echo green > "$tmp/box-mode"
OUT="$(side_gate "$logs/side-green" "$sha2" -- :sans-io:jvmTest)"; rc=$?
check "linux compile: main and test sources of the same commit, both green" "$([ "$rc" -eq 0 ] && has 'both: gate=PASS linux-compile=PASS' && [ "$(box_runs)" = 2 ] && grep -q "^$sha2 -- compileKotlinLinuxX64 compileTestKotlinLinuxX64 " "$tmp/box-runs" && echo 0 || echo 1)"
OUT="$(side_gate "$logs/side-again" "$sha2" -- :sans-io:jvmTest)"; rc=$?
check "linux compile: once a commit when it passed" "$([ "$rc" -eq 0 ] && has 'passed before for these sources' && [ "$(box_runs)" = 2 ] && echo 0 || echo 1)"
rm -rf "${GATE_SNAPSHOT_ROOT:?}/.linux-compile"
OUT="$(GW_MODE=fail side_gate "$logs/side-gate-red" "$sha3" -- :sans-io:jvmTest)"; rc=$?
check "linux compile: green does not hide a red gate" "$([ "$rc" -ne 0 ] && has 'linux-compile=PASS' && ! has 'gate=PASS' && echo 0 || echo 1)"
echo hang > "$tmp/box-mode"; rm -rf "${GATE_SNAPSHOT_ROOT:?}/.linux-compile" "$tmp/box-pid"
side_gate "$logs/side-term" "$sha3" -- :sans-io:jvmTest > "$tmp/side-term.out" & subshell=$!; bg_pids+=("$subshell")
for _ in $(seq 1 200); do [ -s "$tmp/box-pid" ] && break; sleep 0.05; done
outer="$(pgrep -P "$subshell" | head -1)"; kill -TERM "${outer:-$subshell}"; wait "$subshell" 2>/dev/null
for _ in $(seq 1 100); do kill -0 "$(cat "$tmp/box-pid")" 2>/dev/null || break; sleep 0.05; done
check "linux compile: a TERM to the gate ends it too" "$(kill -0 "$(cat "$tmp/box-pid")" 2>/dev/null && echo 1 || echo 0)"

echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]
