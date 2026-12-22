#!/usr/bin/env bash
# fetch-node.sh: a good tarball with the pinned SHA gives the node path; a wrong SHA, a tarball without bin/node (how npm 11 left
# `npm install node@...`: no binary) and a binary of another version each fail with a message naming what is wrong. A fake curl
# serves the tarballs from files.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
script="${FETCH_NODE:-$here/../fetch-node.sh}"
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
pass=0 fail=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; fail=$((fail + 1)); fi; }
sha() { (sha256sum "$1" 2> /dev/null || shasum -a 256 "$1") | awk '{print $1}'; }
mk() { # <dir name> <version it prints> <with binary yes/no> -> $tmp/<name>.tar.gz
  rm -rf "$tmp/w"; mkdir -p "$tmp/w/node-v20.16.0-linux-x64/bin"
  if [ "$3" = yes ]; then printf '#!/bin/sh\necho v%s\n' "$2" > "$tmp/w/node-v20.16.0-linux-x64/bin/node"; chmod +x "$tmp/w/node-v20.16.0-linux-x64/bin/node"; else echo hi > "$tmp/w/node-v20.16.0-linux-x64/README"; fi
  tar -czf "$tmp/$1.tar.gz" -C "$tmp/w" .
}
mkdir -p "$tmp/bin"
cat > "$tmp/bin/curl" <<'C'
#!/usr/bin/env bash
out=""; while [ $# -gt 0 ]; do case "$1" in -o) out="$2"; shift ;; esac; shift; done
[ -e "$FAKE_TARBALL" ] || exit 22
cp "$FAKE_TARBALL" "$out"
C
chmod +x "$tmp/bin/curl"
run() { OUT="$(PATH="$tmp/bin:$PATH" FAKE_TARBALL="$1" bash "$script" 20.16.0 "$2" "$tmp/dest" 2>&1)"; RC=$?; rm -rf "$tmp/dest"; }
mk good 20.16.0 yes; run "$tmp/good.tar.gz" "$(sha "$tmp/good.tar.gz")"
[ $RC = 0 ] && [[ "$OUT" == */node-v20.16.0-linux-x64/bin/node ]]; check "a pinned tarball with the binary gives the node path" $?
run "$tmp/good.tar.gz" 0000
[ $RC != 0 ] && grep -q "pinned value is 0000" <<<"$OUT"; check "a tarball with another SHA-256 fails and names both" $?
mk nobin 20.16.0 no; run "$tmp/nobin.tar.gz" "$(sha "$tmp/nobin.tar.gz")"
[ $RC != 0 ] && grep -q "has no executable node-v20.16.0-linux-x64/bin/node" <<<"$OUT"; check "an archive without bin/node fails and says what it holds" $?
mk other 20.15.0 yes; run "$tmp/other.tar.gz" "$(sha "$tmp/other.tar.gz")"
[ $RC != 0 ] && grep -q "says v20.15.0, expected v20.16.0" <<<"$OUT"; check "a binary of another version fails" $?
run "$tmp/missing.tar.gz" 0000
[ $RC != 0 ] && grep -q "could not download" <<<"$OUT"; check "a download that fails says so" $?
wf="${LINUX_WORKFLOW:-$here/../../workflows/build-linux.yaml}"
! grep -q 'npm install --prefix "$dir" --no-audit --no-fund "node@' "$wf" && grep -q 'fetch-node.sh "${pin%%:\*}"' "$wf"; check "the workflow step fetches the pinned Node and no longer runs npm install node@" $?
echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]
