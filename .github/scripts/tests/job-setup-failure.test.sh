#!/usr/bin/env bash
#
# Tests for job-setup-failure.sh with a stubbed gh: a failed job is reported with its first failed step and its
# error annotation; no failed job of that name prints nothing.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../job-setup-failure.sh"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
pass=0
fail=0
expect() { # <name> <got> <want>
  if [ "$2" = "$3" ]; then pass=$((pass + 1)); else echo "FAIL: $1: got '$2', want '$3'"; fail=$((fail + 1)); fi
}

# The stub answers the two endpoints from fixtures, applying the --jq filter the script passes.
cat >"$tmp/gh" <<'STUB'
#!/usr/bin/env bash
endpoint=$2
filter=""
while [ $# -gt 0 ]; do [ "$1" = --jq ] && filter=$2; shift; done
case "$endpoint" in
  */jobs*) jq -r "$filter" "$FIXTURES/jobs.json" ;;
  */annotations) jq -r "$filter" "$FIXTURES/annotations.json" ;;
esac
STUB
chmod +x "$tmp/gh"
command -v jq >/dev/null || { echo "jq missing, skipping"; exit 0; }

cat >"$tmp/jobs.json" <<'JSON'
{"jobs":[
 {"id":1,"name":"build-linux / Integration Tests (Linux x64)","conclusion":"success","steps":[]},
 {"id":2,"name":"build-linux / Integration Tests (Linux ARM64)","conclusion":"failure","steps":[
   {"name":"Set up job","conclusion":"success"},
   {"name":"apt-get update (only when the cache cannot fully serve)","conclusion":"failure"},
   {"name":"Post job","conclusion":"skipped"}]}]}
JSON
cat >"$tmp/annotations.json" <<'JSON'
[{"annotation_level":"notice","message":"a notice"},{"annotation_level":"failure","message":"Process completed with exit code 100."}]
JSON

run() { FIXTURES="$tmp" GH="$tmp/gh" GITHUB_REPOSITORY=o/r GITHUB_RUN_ID=9 bash "$script" "$1"; }

expect "a failed job is reported with step and error" "$(run 'Integration Tests (Linux ARM64)')" \
  "step 'apt-get update (only when the cache cannot fully serve)' failed: Process completed with exit code 100."
expect "a job that passed reports nothing" "$(run 'Integration Tests (Linux x64)')" ""
expect "an unknown job reports nothing" "$(run 'Nope')" ""

echo "job-setup-failure: $pass passed, $fail failed"
[ "$fail" -eq 0 ]
