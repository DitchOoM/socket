#!/usr/bin/env bash
# bogo-verdict.sh: a run that ran nothing is red, a run as the ledger says writes an empty difference, a changed row is in it. And what
# bogo.yaml promises of itself: actions pinned by commit, read-only, no secrets, a time limit, the difference uploaded also on a red.
set -uo pipefail
cd "$(dirname "$0")/../../.."
script=.github/scripts/bogo-verdict.sh
flow=.github/workflows/bogo.yaml
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
passed=0 failed=0
check() { if "${@:2}"; then passed=$((passed + 1)); else failed=$((failed + 1)); echo "FAIL: $1"; fi; }
fails() { ! "$@" >/dev/null 2>&1; }
quiet() { GITHUB_STEP_SUMMARY="$tmp/summary" "$@" >/dev/null 2>&1; }
results() { python3 -I -c 'print("{" + ",".join("\"T%d\": {\n\"actual\": \"PASS\"}" % i for i in range(int(__import__("sys").argv[1]))) + "}")' "$1"; }

printf '# words\nboringssl abc\nPASS A\nLIBRARY B | JDK | why\n' >"$tmp/ledger"
mkdir "$tmp/none" "$tmp/few" "$tmp/same" "$tmp/other"
results 3 >"$tmp/few/results.json"; cp "$tmp/ledger" "$tmp/few/ledger-proposal.txt"
results 5086 >"$tmp/same/results.json"; printf 'boringssl abc\nLIBRARY B | JDK | why\nPASS A\n' >"$tmp/same/ledger-proposal.txt"
results 5086 >"$tmp/other/results.json"; printf 'boringssl abc\nFAULT A | UNTRIAGED | \nLIBRARY B | JDK | why\n' >"$tmp/other/ledger-proposal.txt"

check "no results is red" fails quiet "$script" "$tmp/ledger" "$tmp/none"
check "three tests is red" fails quiet "$script" "$tmp/ledger" "$tmp/few"
check "the ledger's rows in another order are the ledger" quiet "$script" "$tmp/ledger" "$tmp/same"
check "no difference is an empty file" test ! -s "$tmp/same/ledger.diff"
check "a changed row does not stop the evidence" quiet "$script" "$tmp/ledger" "$tmp/other"
check "the changed row is in the difference" grep -q '^+FAULT A | UNTRIAGED' "$tmp/other/ledger.diff"
check "and in the summary" grep -q '^+FAULT A | UNTRIAGED' "$tmp/summary"

promises() {
  python3 -I - "$1" <<'PY'
import re, sys
t = open(sys.argv[1]).read()
code = "\n".join(l for l in t.split("\n") if not l.lstrip().startswith("#"))
bad = [u for u in re.findall(r"uses:\s*(\S+)", code) if not u.startswith("./") and not re.search(r"@[0-9a-f]{40}$", u)]
perms = re.findall(r"^permissions:\n((?:  .*\n)+)", code, re.M)
if [p.split() for p in perms] != [["contents:", "read"]]: bad.append("permissions")
if len(re.findall(r"permissions:", code)) != 1: bad.append("a job's own permissions")
if "secrets." in code or "pull_request_target" in code: bad.append("secrets")
if not re.search(r"^    timeout-minutes: \d+$", code, re.M): bad.append("time limit")
upload = code[code.index("name: Keep the run's evidence"):]
if "if: always()" not in upload.split("uses:")[0] or "ledger.diff" not in upload: bad.append("the difference is not uploaded on a red")
print(" ".join(bad)); sys.exit(bool(bad))
PY
}
check "bogo.yaml keeps its promises" promises "$flow"
sed 's/@[0-9a-f]\{40\}/@v7/' "$flow" >"$tmp/tag.yaml"
check "an action by tag is seen" fails promises "$tmp/tag.yaml"
sed 's/contents: read/contents: write/' "$flow" >"$tmp/write.yaml"
check "a write permission is seen" fails promises "$tmp/write.yaml"
# The paths that start the run are directories: every TLS source file of the source sets the two runs build is under one of them, and so is
# a file that does not exist yet, whatever it is called.
watched() {
  python3 -I - "$1" <<'PY'
import re, subprocess, sys
t = open(sys.argv[1]).read()
block = t[t.index("  pull_request:"):t.index("\npermissions:")]
globs = re.findall(r'^\s+- "([^"]+)"\s*$', block, re.M)
def rx(g):
    return re.compile("^" + re.escape(g).replace(r"\*\*", ".*").replace(r"\*", "[^/]*") + "$")
rxs = [rx(g) for g in globs]
dirs = ["tcp/src/commonMain", "tcp/src/commonJvmMain", "tcp/src/jvmMain", "tcp/src/linuxMain", "tcp/src/posixNativeImpl",
        "tcp/src/nativeInterop", "src/commonMain/kotlin/com/ditchoom/transport"]
marker = re.compile(r"javax\.net\.ssl|SSL_CTX|ssl_ctx|SSLEngine|TlsRecords|TlsHandler|BoringSSL|openssl", re.I)
files = subprocess.run(["git", "ls-files", "--", *dirs], capture_output=True, text=True, check=True).stdout.split("\n")
tls = []
for f in filter(None, files):
    try:
        text = open(f, errors="replace").read()
    except OSError:
        continue
    if re.search(r"tls|ssl|serverflight|chainrejection", f, re.I) or marker.search(text):
        tls.append(f)
bad = [f for f in tls if not any(r.match(f) for r in rxs)]
# What is not there yet: a new file in each of the directories, with a name that says nothing.
bad += [d + "/kotlin/com/ditchoom/NewThing.kt" for d in dirs if not any(r.match(d + "/kotlin/com/ditchoom/NewThing.kt") for r in rxs)]
if not tls: bad.append("no TLS source file found: the check looks at nothing")
print("\n".join(bad)); sys.exit(bool(bad))
PY
}
check "every TLS source file, and any new one, starts the run" watched "$flow"
sed '/"tcp\/src\/commonJvmMain\/\*\*"/d' "$flow" >"$tmp/narrow.yaml"
check "a directory that is not watched is seen" fails watched "$tmp/narrow.yaml"
# The source is fetched by the id the ledgers were drawn on, and changed by the patch file alone.
pin=$(sed -n 's/^PIN=\([0-9a-f]\{40\}\)$/\1/p' tcp/bogo/build-runner.sh)
for platform in jvm linux; do check "ledger-$platform is of the pinned runner" grep -qx "boringssl $pin" "tcp/bogo/ledger-$platform.txt"; done
check "the patch adds one line and removes none" test "$(grep -cE '^[+-][^+-]' tcp/bogo/runner-test-name.patch)" = 1
echo "passed=$passed failed=$failed"
[ "$failed" = 0 ]
