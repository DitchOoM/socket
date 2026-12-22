#!/usr/bin/env bash
# Guards for quic-quiche/patches: the series lists every patch file once and only existing ones, each file carries a
# header and a diff, and tools/apply.sh (the build's own rule: strict git apply, no fuzz) fails on a patch that is
# applied twice, no longer matches its tree, or is missing from the series.
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="$(cd "$here/../../.." && pwd)"
p="$repo/quic-quiche/patches"
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
fail=0
ok() { if [ "$2" = 0 ]; then echo "ok   $1"; else echo "FAIL $1"; fail=1; fi; }

listed="$(grep -v '^#' "$p/series" | awk 'NF { print $1 }')"
ok "the series has no duplicate" "$([ -z "$(printf '%s\n' "$listed" | sort | uniq -d)" ] && echo 0 || echo 1)"
missing=0; for f in $listed; do [ -f "$p/$f" ] || { echo "listed, absent: $f"; missing=1; }; done
ok "every listed file exists" "$missing"
ondisk="$(cd "$p" && find . -name '*.patch' | sed 's|^\./||' | LC_ALL=C sort)"
ok "every .patch file is listed (an unlisted one would never apply)" "$([ "$ondisk" = "$(printf '%s\n' "$listed" | LC_ALL=C sort)" ] && echo 0 || echo 1)"
bad=0; for f in $listed; do grep -q '^Patch: ' "$p/$f" && grep -q '^For: ' "$p/$f" && grep -q '^Proof: ' "$p/$f" && grep -q '^Kind: ' "$p/$f" && grep -q '^diff --git ' "$p/$f" || { echo "no header or diff: $f"; bad=1; }; done
ok "every patch has Patch/For/Proof/Kind lines and a diff" "$bad"

# apply.sh on a tiny tree with two patches
mkdir -p "$work/t/patches/tools" "$work/t/tree"
cp "$p/tools/apply.sh" "$work/t/patches/tools/"
cd "$work/t/tree" && git init -q . && printf 'one\ntwo\nthree\n' > f.txt && git add f.txt && git -c user.name=x -c user.email=x@x commit -qm base
printf 'one\ntwo\nthree\nfour\n' > f.txt && git diff > "$work/t/patches/a.patch" && git checkout -q f.txt
printf 'one\nTWO\nthree\n' > f.txt && git diff > "$work/t/patches/b.patch" && git checkout -q f.txt
printf 'a.patch\nb.patch\n' > "$work/t/patches/series"
apply() { bash "$work/t/patches/tools/apply.sh" "$work/t/tree" "$@" >/dev/null 2>&1; }
apply && ok "a matching series applies" 0 || ok "a matching series applies" 1
if apply; then ok "applying the series twice fails" 1; else ok "applying the series twice fails" 0; fi
git checkout -q f.txt
printf 'one\nchanged\nthree\n' > f.txt && git -c user.name=x -c user.email=x@x commit -qam moved
if apply; then ok "a patch whose text moved fails (no fuzz)" 1; else ok "a patch whose text moved fails (no fuzz)" 0; fi
exit "$fail"
