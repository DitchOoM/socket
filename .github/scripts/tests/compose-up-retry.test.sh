#!/usr/bin/env bash
#
# Tests for test-harness/compose-up-retry.sh with a fake `docker`: a pull that fails is retried and may recover, one that
# keeps failing ends in a non-zero exit (the caller decides what that stops), and one that never answers is ended by the
# attempt limit instead of holding the job until its own limit.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../../../test-harness/compose-up-retry.sh"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
pass=0
fail=0
mkdir -p "$tmp/bin"

cat > "$tmp/bin/docker" <<'DOCKER'
#!/usr/bin/env bash
n=$(($(cat "$FAKE_DIR/count" 2>/dev/null || echo 0) + 1)); echo "$n" > "$FAKE_DIR/count"
case "$FAKE_MODE" in
  ok) exit 0 ;;
  failtwice) [ "$n" -ge 3 ] && exit 0; exit 1 ;;
  fail) exit 1 ;;
  hang) exec sleep 60 ;;
esac
DOCKER
chmod +x "$tmp/bin/docker"

run() { # <mode> [extra env...] -> RC, ATTEMPTS, SECS
  local mode=$1; shift
  rm -f "$tmp/count"
  local start=$SECONDS
  env PATH="$tmp/bin:$PATH" FAKE_DIR="$tmp" FAKE_MODE="$mode" COMPOSE_UP_BACKOFF=0 "$@" "$script" svc > "$tmp/out" 2>&1
  RC=$?
  SECS=$((SECONDS - start))
  ATTEMPTS=$(cat "$tmp/count" 2>/dev/null || echo 0)
}

check() { # <name> <status>
  if [ "$2" -eq 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; cat "$tmp/out"; fail=$((fail + 1)); fi
}

run ok
[ "$RC" -eq 0 ] && [ "$ATTEMPTS" -eq 1 ]; check "a harness that comes up first time is one attempt" $?

run failtwice
[ "$RC" -eq 0 ] && [ "$ATTEMPTS" -eq 3 ]; check "a pull that fails twice and then answers recovers" $?

run fail
[ "$RC" -eq 1 ] && [ "$ATTEMPTS" -eq 3 ] && grep -q 'failed to come up after 3 attempts' "$tmp/out"; check "a pull that never answers well ends in a non-zero exit after every attempt" $?

run fail COMPOSE_UP_ATTEMPTS=1
[ "$RC" -eq 1 ] && [ "$ATTEMPTS" -eq 1 ]; check "COMPOSE_UP_ATTEMPTS sets the attempts" $?

if timeout --version > /dev/null 2>&1; then
  run hang COMPOSE_UP_TIMEOUT=1 COMPOSE_UP_ATTEMPTS=2
  [ "$RC" -eq 1 ] && [ "$ATTEMPTS" -eq 2 ] && [ "$SECS" -lt 30 ]; check "an attempt that never answers is ended by the limit and counts as failed" $?
else
  echo "skip: no GNU timeout here, the hang case is not run"
fi

echo "passed: $pass, failed: $fail"
[ "$fail" -eq 0 ]
