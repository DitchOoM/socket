#!/usr/bin/env bash
#
# scripts/FetchSource.java: what a build fetches from github.com. A server here answers what the test tells it, one line a request.
set -uo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
tmp="$(cd "$(mktemp -d)" && pwd -P)"
server=""
trap '[ -z "$server" ] || kill "$server" 2>/dev/null; rm -rf "$tmp"' EXIT
pass=0 fail=0
check() { if [ "$2" -eq 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; cat "$tmp/err"; fail=$((fail + 1)); fi; }

mkdir "$tmp/classes" "$tmp/src" "$tmp/bin"
javac -d "$tmp/classes" "$root/scripts/FetchSource.java" || exit 1
echo "a source" >"$tmp/src/file"; tar -czf "$tmp/good.tar.gz" -C "$tmp/src" file
sha="$(python3 -I -c 'import hashlib,sys; print(hashlib.sha256(open(sys.argv[1],"rb").read()).hexdigest())' "$tmp/good.tar.gz")"
cat >"$tmp/server.py" <<'PY'
import http.server, os, sys, time
tmp = sys.argv[1]
good = open(f"{tmp}/good.tar.gz", "rb").read()
class H(http.server.BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def do_GET(self):
        with open(f"{tmp}/asked", "a") as f: f.write(self.path + "\n")
        plan = open(f"{tmp}/plan").read().split()
        open(f"{tmp}/plan", "w").write(" ".join(plan[1:]))
        what = plan[0] if plan else "500"
        if what == "slow":
            time.sleep(4); return
        if what == "moved":
            self.send_response(302); self.send_header("Location", "/elsewhere"); self.end_headers(); return
        body = good if what in ("200", "cut") else b"other bytes" if what == "other" else b"no"
        self.send_response(200 if what in ("200", "cut", "other") else int(what))
        self.send_header("Content-Length", str(len(body))); self.end_headers()
        self.wfile.write(body[: len(body) // 2] if what == "cut" else body)
s = http.server.ThreadingHTTPServer(("127.0.0.1", 0), H)
open(f"{tmp}/port.new", "w").write(str(s.server_address[1])); os.rename(f"{tmp}/port.new", f"{tmp}/port")
s.serve_forever()
PY
python3 -I "$tmp/server.py" "$tmp" & server=$!
for _ in $(seq 1 200); do [ -e "$tmp/port" ] && break; sleep 0.05; done
url="http://127.0.0.1:$(cat "$tmp/port")/liburing.tar.gz"
store="$tmp/store"
fetch() { # <plan>: sets rc, asked, out
  echo "$1" >"$tmp/plan"; : >"$tmp/asked"
  out="$(FETCH_PAUSES="${pauses:-0 0 0 0}" FETCH_TIMEOUT_SECONDS=2 java -cp "$tmp/classes" FetchSource archive "$url" "$sha" "$store" 2>"$tmp/err")"; rc=$?
  asked="$(wc -l <"$tmp/asked" | tr -d ' ')"
}
said() { grep -qF -- "$1" "$tmp/err"; }
kept() { cmp -s "$store/$sha.tar.gz" "$tmp/good.tar.gz"; }
empty() { [ -z "$(ls -A "$store" 2>/dev/null)" ]; }

fetch "504 504 200"
check "504, 504, 200: fetched at the third request" "$([ $rc -eq 0 ] && [ "$asked" = 3 ] && kept && [ "$out" = "$store/$sha.tar.gz" ] && echo 0 || echo 1)"
check "each failure is said, with its status" "$([ "$(grep -c 'status 504; try' "$tmp/err")" = 2 ] && echo 0 || echo 1)"
fetch ""
check "the next build takes it from the store: no request" "$([ $rc -eq 0 ] && [ "$asked" = 0 ] && [ "$out" = "$store/$sha.tar.gz" ] && echo 0 || echo 1)"
echo damaged >"$store/$sha.tar.gz"
fetch "200"
check "a damaged stored archive is not used; it is fetched again" "$([ $rc -eq 0 ] && [ "$asked" = 1 ] && kept && echo 0 || echo 1)"
rm -rf "$store"
fetch "404 200"
check "a 404 fails at once" "$([ $rc -eq 1 ] && [ "$asked" = 1 ] && said 'answered 404' && empty && echo 0 || echo 1)"
fetch "other 200"
check "a wrong hash fails at once and nothing is kept" "$([ $rc -eq 1 ] && [ "$asked" = 1 ] && said "expected $sha" && empty && echo 0 || echo 1)"
fetch "cut slow 429 200"
check "a cut connection, no answer in time and a 429 are tried again" "$([ $rc -eq 0 ] && [ "$asked" = 4 ] && kept && said 'no complete answer within 2 s' && said 'status 429' && echo 0 || echo 1)"
rm -rf "$store"
fetch "moved 200"
check "a redirect is followed (github.com sends archives elsewhere)" "$([ $rc -eq 0 ] && [ "$asked" = 2 ] && kept && echo 0 || echo 1)"
rm -rf "$store"
fetch "500 502 503 504 500 200"
check "it gives up after the last pause, saying the last reason" "$([ $rc -eq 1 ] && [ "$asked" = 5 ] && said 'status 500, 5 times' && empty && echo 0 || echo 1)"
began=$SECONDS; pauses="0 1"; fetch "504 504 200"; pauses=""
check "it waits as long as it says" "$([ $rc -eq 0 ] && said 'try 3 of 3 in 1 s' && [ $((SECONDS - began)) -ge 1 ] && echo 0 || echo 1)"
default="$(sed -n 's/.*getOrDefault("FETCH_PAUSES", "\([^"]*\)").*/\1/p' "$root/scripts/FetchSource.java")"
check "the default pauses grow" "$([ -n "$default" ] && [ "$(tr ' ' '\n' <<<"$default" | sort -nu | tr '\n' ' ')" = "$default " ] && echo 0 || echo 1)"

# ---- the clone: the real git on a repository of this test, with a submodule, behind a stub that fails first when told to
real="$(command -v git)"
export GIT_CONFIG_GLOBAL="$tmp/gitconfig" GIT_CONFIG_NOSYSTEM=1
"$real" config --global protocol.file.allow always
"$real" config --global user.name t; "$real" config --global user.email t@example.invalid; "$real" config --global init.defaultBranch main
for r in sub up; do "$real" init -q "$tmp/$r"; echo "$r" >"$tmp/$r/$r.txt"; "$real" -C "$tmp/$r" add "$r.txt"; "$real" -C "$tmp/$r" commit -qm one; done
"$real" -C "$tmp/up" submodule --quiet add "file://$tmp/sub" deps/sub; "$real" -C "$tmp/up" commit -qm two; "$real" -C "$tmp/up" tag 1.0
commit="$("$real" -C "$tmp/up" rev-parse 1.0)"
cat >"$tmp/bin/git" <<STUB
#!/usr/bin/env bash
echo x >>"$tmp/asked"
line="\$(head -1 "$tmp/plan")"; tail -n +2 "$tmp/plan" >"$tmp/plan.new"; mv "$tmp/plan.new" "$tmp/plan"
if [ -n "\$line" ]; then mkdir -p "\${@: -1}"; echo half >"\${@: -1}/half"; echo "\$line" >&2; exit 128; fi
exec "$real" "\$@"
STUB
chmod +x "$tmp/bin/git"
clone() { # <tag> <plan>
  rm -rf "$tmp/clone"; again "$@"
}
again() { # the same with the folder left as it is
  printf '%s\n' "$2" >"$tmp/plan"; : >"$tmp/asked"
  PATH="$tmp/bin:$PATH" FETCH_PAUSES="0 0 0" java -cp "$tmp/classes" FetchSource clone "file://$tmp/up" "$1" "$commit" "$tmp/clone" 2>"$tmp/err"; rc=$?
  asked="$(wc -l <"$tmp/asked" | tr -d ' ')"
}
clone 1.0 "fatal: unable to access 'https://github.com/x/': The requested URL returned error: 504
error: RPC failed; curl 56 Recv failure: Connection reset by peer"
check "clone: a 504 and a broken connection are tried again, from an empty folder" "$([ $rc -eq 0 ] && [ -f "$tmp/clone/up.txt" ] && [ ! -e "$tmp/clone/half" ] && [ ! -e "$tmp/.clone.part" ] && echo 0 || echo 1)"
check "clone: the submodule is there and works where the clone ended up" "$([ -f "$tmp/clone/deps/sub/sub.txt" ] && "$real" -C "$tmp/clone" submodule --quiet foreach 'git status --porcelain' && "$real" -C "$tmp/clone/deps/sub" rev-parse -q --verify HEAD >/dev/null && echo 0 || echo 1)"
again 1.0 ""
check "clone: one that is there at its commit is not cloned again" "$([ $rc -eq 0 ] && [ -f "$tmp/clone/up.txt" ] && ! said Cloning && echo 0 || echo 1)"
echo later >"$tmp/up/up.txt"; "$real" -C "$tmp/up" commit -qam three; "$real" -C "$tmp/up" tag -f 1.0 >/dev/null
moved="$("$real" -C "$tmp/up" rev-parse 1.0)"
clone 1.0 ""
check "clone: a moved tag fails, once, naming both commits, and leaves no folder" "$([ $rc -eq 1 ] && said "names $moved, expected $commit" && [ ! -e "$tmp/clone" ] && [ ! -e "$tmp/.clone.part" ] && echo 0 || echo 1)"
"$real" clone -q "$tmp/up" "$tmp/clone"; again 1.0 ""
check "clone: a folder at another commit fails (a restored cache)" "$([ $rc -eq 1 ] && said "is at $moved, expected $commit" && echo 0 || echo 1)"
rm -rf "$tmp/clone/.git"; again 1.0 ""
check "clone: so does a folder without a commit" "$([ $rc -eq 1 ] && said "no commit git can read" && echo 0 || echo 1)"
clone 9.9 ""
check "clone: a tag that is not there fails at once and leaves no folder" "$([ $rc -eq 1 ] && [ "$asked" = 1 ] && [ ! -e "$tmp/clone" ] && echo 0 || echo 1)"

# ---- the builds use it, and nothing beside it
others="$(cd "$root" && git grep -nE 'openStream\(\)\.use|"clone",$|ProcessBuilder\("(git|curl|wget)"' -- '*.gradle.kts' | grep -v 'quic-quiche/build.gradle.kts.*"clone",$' || true)"
check "no build script opens a download of its own" "$([ -z "$others" ] && [ "$(cd "$root" && git grep -lF 'FetchSource.java' -- '*.gradle.kts' | wc -l | tr -d ' ')" -ge 2 ] && echo 0 || { echo "$others" >&2; echo 1; })"
unpinned="$(cd "$root" && git grep -nE 'git clone .*(https?:|git@)|"clone"' -- '*.kts' '*Dockerfile*' '.github/workflows' '.github/actions' '.github/scripts/*.sh' '.github/scripts/*.py' scripts |
  grep -vE 'FetchSource\.java|/tests/|:[0-9]+: *(#|//|\*)|fetchSource\(listOf\("clone"' | cut -d: -f1 | sort -u | grep -v '^\.github/workflows/build-haproxy-qns.yaml$')"
check "nothing else clones a repository without a commit (build-haproxy-qns.yaml checks out the commits it names)" "$([ -z "$unpinned" ] && grep -qE '^quicheCommit = "[0-9a-f]{40}"$' "$root/gradle/libs.versions.toml" && echo 0 || { echo "$unpinned" >"$tmp/err"; echo 1; })"
check "the nightly job keeps the archives in the cache folder CI restores" "$(grep -q 'gradlew fetchSourceArchives' "$root/.github/workflows/native-deps-freshness.yaml" && grep -q 'caches/source-archives' "$root/build.gradle.kts" && echo 0 || echo 1)"

echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
