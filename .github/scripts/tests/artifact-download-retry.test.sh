#!/usr/bin/env bash
#
# Tests for artifact-download-retry.sh, driven by a fake `gh` on PATH.
#
# The assumption under test is the one that cost run 34249480099 three attempts: a 403 is transient and
# must be retried, while a genuine error must fail on the FIRST attempt with its output intact.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../artifact-download-retry.sh"
pass=0
fail=0

check() { # <name> <expected-exit> <actual-exit> <output> [<must-contain>]
  local name="$1" want="$2" got="$3" out="$4" needle="${5:-}"
  if [ "$want" != "$got" ]; then
    echo "FAIL: $name — expected exit $want, got $got"; echo "$out" | sed 's/^/    /'; fail=$((fail + 1)); return
  fi
  if [ -n "$needle" ] && ! grep -qF "$needle" <<<"$out"; then
    echo "FAIL: $name — output missing '$needle'"; echo "$out" | sed 's/^/    /'; fail=$((fail + 1)); return
  fi
  echo "ok: $name"; pass=$((pass + 1))
}

run() { # <fake-gh-body> -> sets OUT/RC
  local body="$1"; shift
  local tmp; tmp="$(mktemp -d)"
  printf '#!/usr/bin/env bash\n%s\n' "$body" >"$tmp/gh"
  chmod +x "$tmp/gh"
  OUT="$(PATH="$tmp:$PATH" GITHUB_RUN_ID=1 GITHUB_REPOSITORY=o/r ARTIFACT_RETRY_DELAY=0 \
         ATTEMPT_FILE="$tmp/n" SCRIPT="$script" RUNNER_TEMP="$tmp" bash "$script" "$@" 2>&1)"
  RC=$?
  rm -rf "$tmp"
}

# A 403 that clears: must be retried and must succeed.
run 'n=$(cat "$ATTEMPT_FILE" 2>/dev/null || echo 0); n=$((n+1)); echo "$n" >"$ATTEMPT_FILE"
     if [ "$1" = "run" ] && [ "$n" -lt 3 ]; then echo "Failed request: (403) Forbidden: Error from intermediary" >&2; exit 1; fi
     exit 0' art dest
check "a 403 that clears is retried to success" 0 "$RC" "$OUT" "retrying"

# A real error (the run's listing answers and does not name it): must NOT be retried, and must say so.
run 'if [ "$1" = "api" ]; then echo 0; exit 0; fi
     echo "artifact not found" >&2; exit 1' art dest
check "a genuine failure is not retried" 1 "$RC" "$OUT" "non-transient"

# A 403 that never clears: exhausts attempts, then captures which kind of 403 it was.
run 'if [ "$1" = "run" ]; then echo "(403) Forbidden" >&2; exit 1; fi
     if [ "$1" = "api" ]; then echo "quiche-linux-natives-full	expired=false	23528734b"; exit 0; fi
     exit 0' art dest
check "a persistent 403 is captured, not guessed at" 1 "$RC" "$OUT" "edge rejection, not permissions"

# A 403 whose listing ALSO fails is a different diagnosis and must say the other thing.
run 'echo "(403) Forbidden" >&2; exit 1' art dest
check "a token that cannot list is diagnosed as permissions" 1 "$RC" "$OUT" "not an edge rejection"

# Not Found for an artifact this run's listing names: the service lagging its own listing just after the
# upload finalized (run 44967402750). Retried to success.
run 'n=$(cat "$ATTEMPT_FILE" 2>/dev/null || echo 0)
     if [ "$1" = "api" ]; then echo 1; exit 0; fi
     n=$((n+1)); echo "$n" >"$ATTEMPT_FILE"
     if [ "$n" -lt 2 ]; then echo "HTTP 404: Not Found" >&2; exit 1; fi
     exit 0' art dest
check "a not-found for a listed artifact is retried to success" 0 "$RC" "$OUT" "retrying"

# Not Found for an artifact the listing does not name: genuinely missing, not retried.
run 'if [ "$1" = "api" ]; then echo 0; exit 0; fi
     echo "HTTP 404: Not Found" >&2; exit 1' art dest
check "a not-found for an unlisted artifact is not retried" 1 "$RC" "$OUT" "non-transient"

# Not Found while the listing itself fails (gh prints the 5xx body on stdout): whether the artifact exists is unknown,
# so the download is retried, never called a non-transient failure.
run 'n=$(cat "$ATTEMPT_FILE" 2>/dev/null || echo 0)
     if [ "$1" = "api" ]; then echo "{\"message\":\"Server Error\"}"; exit 1; fi
     n=$((n+1)); echo "$n" >"$ATTEMPT_FILE"
     if [ "$n" -lt 2 ]; then echo "HTTP 404: Not Found" >&2; exit 1; fi
     exit 0' art dest
check "a not-found while the listing fails is retried" 0 "$RC" "$OUT" "retrying"

# gh that reaches nobody says so in words of its own (run 52743323111: 30 s without an answer): no answer about the artifact.
run 'n=$(cat "$ATTEMPT_FILE" 2>/dev/null || echo 0); n=$((n+1)); echo "$n" >"$ATTEMPT_FILE"
     if [ "$n" -lt 2 ]; then printf "error connecting to api.github.com\ncheck your internet connection or https://githubstatus.com\n" >&2; exit 1; fi
     exit 0' art dest
check "an api that cannot be reached is retried" 0 "$RC" "$OUT" "retrying"

# Two at once: the first run's download starts a whole second run, which meets a 403 that clears. Each has its own log, so both end well.
run 'if [ -z "${INNER:-}" ]; then
       INNER=1 ATTEMPT_FILE="$ATTEMPT_FILE.inner" bash "$SCRIPT" inner dest || { echo "the inner run failed"; exit 1; }
       exit 0
     fi
     n=$(cat "$ATTEMPT_FILE" 2>/dev/null || echo 0); n=$((n+1)); echo "$n" >"$ATTEMPT_FILE"
     if [ "$n" -lt 2 ]; then echo "(403) Forbidden" >&2; exit 1; fi
     exit 0' art dest
check "two downloads at the same time do not share a log" 0 "$RC" "$OUT" "Transient failure downloading 'inner'"

# The same kind anywhere: a mktemp template whose X's are not its end is one fixed name on macOS.
fixed="$(grep -rnE 'mktemp[^)]*XXX[^X"'"'"' )}`;|&]' "$here/.." "$here/../../actions" "$here/../../workflows" "$here/../../../scripts" \
  --include='*.sh' --include='*.yaml' --include='*.yml' | grep -v 'artifact-download-retry')"
check "no mktemp template goes on after its X's" 0 "$([ -z "$fixed" ] && echo 0 || echo 1)" "$fixed"

echo "---"
echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
