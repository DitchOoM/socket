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
chmod +x "$bin"/*
export PATH="$bin:$PATH"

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
  while [ ! -e "${GW_RELEASE:?}" ]; do sleep 0.2; done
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

export GATE_SNAPSHOT_ROOT="$root" GATE_SNAPSHOT_REMOTE_ROOT="$rroot" GW_OUT="$out" GATE_SNAPSHOT_MIN_GB=20
gate() { bash "$script" --repo "$repo" "$@" 2>&1; }

# --- success
OUT="$(gate --log "$logs/ok" "$sha2" -- :sans-io:jvmTest)"; rc=$?
check "success: exit 0 and a PASS summary line" "$([ "$rc" -eq 0 ] && has "result=PASS" && has "commit=$s2" && has "log=$logs/ok" && echo 0 || echo 1)"
check "success: ran in a snapshot, not the live repo" "$([ "$(cat "$out/pwd")" != "$repo" ] && case "$(cat "$out/pwd")" in "$root"/fake-*) true ;; *) false ;; esac && echo 0 || echo 1)"
check "success: default flags added, task passed" "$(grep -qx -- --build-cache "$out/args" && ! grep -qx -- --no-build-cache "$out/args" && grep -qx -- --init-script "$out/args" && grep -q 'gate-build-cache.init.gradle$' "$out/args" && grep -qx -- --no-scan "$out/args" && grep -qx -- --no-watch-fs "$out/args" && grep -qx -- --max-workers=4 "$out/args" && grep -qx -- -Dorg.gradle.daemon.idletimeout=600000 "$out/args" && grep -qx :sans-io:jvmTest "$out/args" && echo 0 || echo 1)"
check "success: evidence copied even when green" "$([ -f "$logs/ok/evidence/build/test-results/jvmTest/r.xml" ] && [ -f "$logs/ok/gradle.log" ] && echo 0 || echo 1)"
check "success: checkout removed, nothing left behind" "$([ -z "$(ls "$root" | grep -v '^\.')" ] && ! git -C "$repo" worktree list | grep -q gate-snapshots && has "left behind: 0 worktrees, 0 bundles" && echo 0 || echo 1)"

# --- options already present are not doubled
OUT="$(gate --log "$logs/opt" "$sha2" -- --build-cache --max-workers=2 :x:test)"
check "caller's --build-cache and --max-workers kept" "$(! grep -qx -- --no-build-cache "$out/args" && grep -qx -- --max-workers=2 "$out/args" && ! grep -qx -- --max-workers=4 "$out/args" && echo 0 || echo 1)"

OUT="$(GATE_SNAPSHOT_BUILD_CACHE=off gate --log "$logs/nocache" "$sha2" -- :x:test)"
check "GATE_SNAPSHOT_BUILD_CACHE=off: --no-build-cache and no init script" "$(grep -qx -- --no-build-cache "$out/args" && ! grep -qx -- --init-script "$out/args" && echo 0 || echo 1)"
OUT="$(gate --log "$logs/nocache2" "$sha2" -- --no-build-cache :x:test)"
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

# --- TERM mid-run
rm -f "$out"/started-* "$tmp/rel"
GW_MODE=hang GW_RELEASE="$tmp/rel" bash "$script" --repo "$repo" --log "$logs/term" "$sha2" -- :t > "$tmp/term.out" 2>&1 &
tp=$!; bg_pids+=("$tp")
for _ in $(seq 100); do [ -e "$out/started-$s2" ] && break; sleep 0.1; done
kill -TERM "$tp"; wait "$tp"; rc=$?; OUT="$(cat "$tmp/term.out")"
check "TERM: exit 143, summary, evidence, checkout gone" "$([ "$rc" -eq 143 ] && has "result=FAIL(143)" && [ -f "$logs/term/evidence/build/test-results/jvmTest/r.xml" ] && [ -z "$(ls "$root" | grep -v '^\.')" ] && ! git -C "$repo" worktree list | grep -q gate-snapshots && echo 0 || echo 1)"

# --- same-sha lock, different sha in parallel
rm -f "$out"/started-* "$tmp/rel"
GW_MODE=hang GW_RELEASE="$tmp/rel" bash "$script" --repo "$repo" --log "$logs/l1" "$sha2" -- :a > "$tmp/l1.out" 2>&1 &
p1=$!; bg_pids+=("$p1")
for _ in $(seq 100); do [ -e "$out/started-$s2" ] && break; sleep 0.1; done
rm -f "$out/started-$s2"
GW_MODE=hang GW_RELEASE="$tmp/rel" bash "$script" --repo "$repo" --log "$logs/l2" "$sha2" -- :b > "$tmp/l2.out" 2>&1 &
p2=$!; bg_pids+=("$p2")
GW_MODE=hang GW_RELEASE="$tmp/rel" bash "$script" --repo "$repo" --log "$logs/l3" "$sha1" -- :c > "$tmp/l3.out" 2>&1 &
p3=$!; bg_pids+=("$p3")
for _ in $(seq 100); do [ -e "$out/started-$s1" ] && break; sleep 0.1; done
sleep 1
OUT="same sha waited: $(ls "$out")"
check "same sha waits while another commit runs at once" "$([ -e "$out/started-$s1" ] && [ ! -e "$out/started-$s2" ] && echo 0 || echo 1)"
touch "$tmp/rel"
wait "$p1"; r1=$?; wait "$p2"; r2=$?; wait "$p3"; r3=$?
check "locked gates all finish green once released" "$([ "$r1$r2$r3" = 000 ] && [ -e "$out/started-$s2" ] && echo 0 || echo 1)"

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

echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]
