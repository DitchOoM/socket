#!/usr/bin/env bash
# nightly-report.py: a red test is one line with its platform, commit and rate; a job that is not green is listed; a skipped one is NOT
# RUN and not red; and nightly-gate.sh says no while a release or test run of the branch is active, and when GitHub does not answer.
set -u
here="$(cd "$(dirname "$0")/.." && pwd)"
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
fail=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; else echo "FAIL: $1"; cat "$tmp/md" "$tmp/err" 2>/dev/null | sed 's/^/    /'; fail=1; fi; }
mkdir -p "$tmp/r/a" "$tmp/r/b"
it() { printf '{"n":%s,"condition":"%s","seconds":5,"tests":9,"failed":[%s]}' "$1" "$2" "$3"; }
echo "{\"leg\":\"Linux x64, JDK 25\",\"commit\":\"0123456789abcdef\",\"iterations\":[$(it 1 plain ''),$(it 2 busy '"a.B.c[jvm]"'),$(it 3 plain ''),$(it 4 busy '"a.B.c[jvm]"')]}" > "$tmp/r/a/result.json"
echo "{\"leg\":\"Windows x64\",\"commit\":\"0123456789abcdef\",\"iterations\":[$(it 1 plain '')]}" > "$tmp/r/b/result.json"
job() { printf '{"name":"%s","conclusion":%s,"html_url":"u"}' "$1" "$2"; }
echo "[$(job Report null),$(job good '"success"'),$(job 'deep / Lincheck deep (1)' '"cancelled"'),$(job 'interop / build-linux / x' '"skipped"'),$(job bogo '"skipped"')]" > "$tmp/jobs"
echo '[{"name":"timing-evidence-linux","id":7},{"name":"quiche-linux-natives-full","id":8}]' > "$tmp/arts"
report() { python3 -I "$here/nightly-report.py" --jobs "$tmp/jobs" --artifacts "$tmp/arts" --results "$1" --run-url https://x/1 --commit 0123456789abcdef --branch integrate/5.0-alpha20 > "$tmp/md" 2> "$tmp/err"; }
report "$tmp/r"
grep -qF '| `a.B.c[jvm]` | Linux x64, JDK 25 | `0123456789` | 2/4 | plain 0/2, busy 2/2 |' "$tmp/md"; check "test, platform, commit, rate and condition on one line" $?
grep -qF '| deep / Lincheck deep (1) | cancelled |' "$tmp/md"; check "a cancelled job is red" $?
grep -q '^red=2$' "$tmp/err"; check "one red test and one red job are two" $?
grep -q 'NOT RUN: bogo\.' "$tmp/md"; check "a skipped job is not run, a build not needed is no news" $?
grep -q 'timing-evidence-linux' "$tmp/md" && ! grep -q 'natives-full' "$tmp/md"; check "the evidence is linked, other artifacts are not" $?
echo "[$(job Report null),$(job good '"success"')]" > "$tmp/jobs"; report "$tmp/r/b"
grep -q '^red=0$' "$tmp/err"; check "a green night has no red" $?

mkdir "$tmp/bin"
printf '#!/usr/bin/env bash\n[ -e "%s/down" ] && exit 1\ncase "$*" in *status=in_progress*) cat "%s/active" ;; esac\nexit 0\n' "$tmp" "$tmp" > "$tmp/bin/gh"; chmod +x "$tmp/bin/gh"
gate() { : > "$tmp/out"; PATH="$tmp/bin:$PATH" GITHUB_REPOSITORY=o/r GITHUB_OUTPUT="$tmp/out" bash "$here/nightly-gate.sh" integrate/5.0-alpha20 > /dev/null 2>&1; grep -m1 '^go=' "$tmp/out"; }
: > "$tmp/active"; [ "$(gate)" = go=true ]; check "free runners: go" $?
echo "nightly-alpha.yaml 5" > "$tmp/active"; [ "$(gate)" = go=true ]; check "the nightly does not stop for itself" $?
echo "alpha.yaml 6" > "$tmp/active"; [ "$(gate)" = go=false ]; check "a release run: stay away" $?
echo "review.yaml 6" > "$tmp/active"; [ "$(gate)" = go=false ]; check "a test run of the branch: stay away" $?
: > "$tmp/active"; touch "$tmp/down"; [ "$(gate)" = go=false ]; check "no answer from GitHub: stay away" $?

# nightly-issue.sh: the first red night opens the issue, later ones edit it (newest first, 14 kept) and comment.
rm "$tmp/down"
cat > "$tmp/bin/gh" <<G
#!/usr/bin/env bash
echo "\$1 \$2" >> "$tmp/calls"
case "\$1 \$2" in
  "issue list") cat "$tmp/number" ;;
  "issue view") cat "$tmp/body" ;;
  "issue create" | "issue edit") while [ "\$1" != --body-file ]; do shift; done; cp "\$2" "$tmp/body" ;;
esac
G
night() { : > "$tmp/calls"; printf '%s\n' "$1" > "$tmp/page"; PATH="$tmp/bin:$PATH" RUN_URL=https://x/1 bash "$here/nightly-issue.sh" "$tmp/page" > "$tmp/err" 2>&1; }
: > "$tmp/number"; night "night 1"
grep -q '^issue create' "$tmp/calls" && grep -q '^night 1$' "$tmp/body"; check "the first red night opens the issue" $?
echo 5 > "$tmp/number"; for i in $(seq 2 20); do night "night $i"; done
grep -q '^issue edit' "$tmp/calls" && grep -q '^issue comment' "$tmp/calls"; check "a later one edits it and comments" $?
[ "$(grep -E '^night [0-9]+$' "$tmp/body" | tr -dc '0-9\n' | tr '\n' ' ')" = "20 19 18 17 16 15 14 13 12 11 10 9 8 7 " ]; check "newest first, 14 nights, each once" $?
night "$(head -c 70000 /dev/zero | tr '\0' x)"; [ "$(wc -c < "$tmp/body")" -lt 65000 ]; check "a huge page still fits an issue" $?

# lincheck-shards.py reads the real workflow, and refuses one it does not understand.
wf="$here/../workflows/build-linux.yaml"
python3 -I "$here/lincheck-shards.py" "$wf" | python3 -I -c 'import json,sys; s=json.load(sys.stdin); assert len(s)>=2 and all(x["args"] for x in s)'; check "the deep Lincheck shards are the test run's" $?
sed 's/-PlincheckExclude=/-Pother=/' "$wf" > "$tmp/wf"; ! python3 -I "$here/lincheck-shards.py" "$tmp/wf" > /dev/null 2>&1; check "a matrix without a rest is an error" $?
exit $fail
