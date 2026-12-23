#!/usr/bin/env bash
#
# What tests and developer tools fetch is named so that every run gets the same: images by digest, Python packages by version and hash,
# quic-go by commit; and somebody moves each of them (dependabot.yml, quic-interop-peer-pins.yaml).
set -uo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
pass=0 fail=0
check() { if [ -z "$2" ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; printf '%s\n' "$2"; fail=$((fail + 1)); fi; }
cd "$root" || exit 1
vendored='^test-harness/quic-interop/runner/'

images="$(git ls-files | grep -E '(Dockerfile|Containerfile)$|^test-harness/[^/]*\.ya?ml$' | grep -vE "$vendored" |
  xargs grep -nE '^(FROM|[[:space:]]+image:) ' | sed -E 's/:[0-9]+:(FROM|[[:space:]]+image:) +/ /' | awk '{print $1, $2}')"
[ "$(wc -l <<<"$images")" -ge 20 ] || check "the images are found" "only: $images"
check "every image has a digest (ours, ghcr.io/ditchoom, are built from this repository)" \
  "$(grep -vE ' ghcr\.io/ditchoom/| [^ ]+:[^ @]+@sha256:[0-9a-f]{64}$' <<<"$images")"
# ubuntu:24.04 is left out: the Linux gate image keeps the digest its results were made with.
check "one tag has one digest everywhere, also in the consumers' harness file, which dependabot does not read" \
  "$(awk '{print $2}' <<<"$images" | grep '@' | sort -u | sed 's/@.*//' | uniq -d | grep -v '^ubuntu:24.04$')"

for dir in http3/docker-interop http3/qpack-diff test-harness/quic-interop; do
  python3 -I - "$dir/requirements.txt" >"$tmp/out" <<'PY'
import re, sys
text = open(sys.argv[1]).read().replace("\\\n", " ")
lines = [l for l in text.split("\n") if l.strip() and not l.lstrip().startswith("#")]
if not lines: print("no packages")
for l in lines:
    if not re.match(r"[A-Za-z0-9._-]+==\S+ .*--hash=sha256:[0-9a-f]{64}", l): print(l[:80])
PY
  check "$dir: every package has a version and hashes" "$(cat "$tmp/out")"
done
check "the interop runner's own list is covered" "$(comm -23 <(sed -E 's/[^A-Za-z0-9._-].*//' test-harness/quic-interop/runner/requirements.txt | sort -u) <(sed -nE 's/^([A-Za-z0-9._-]+)==.*/\1/p' test-harness/quic-interop/requirements.txt | sort -u))"
check "nothing installs a Python package without its hash" \
  "$(git grep -nE 'pip3? install' -- .github scripts http3 test-harness ':!test-harness/quic-interop/runner' ':!.github/scripts/tests' | grep -vE -- '--require-hashes|\.md:|: *#|:[0-9]+:(#|Run |\* )|pyyaml|\.py:|\.kt:')"

check "dependabot reads every folder with an image" "$(comm -23 <(git ls-files | grep -E '(Dockerfile|Containerfile)$' | grep -vE "$vendored" | sed -E 's#^#/#; s#/[^/]*$##' | sort -u) \
  <(sed -nE 's/^ +- "(\/[^"]*)"$/\1/p' .github/dependabot.yml | sort -u))"
python3 -I - .github/dependabot.yml >"$tmp/out" <<'PY'
import re, sys
for block in re.split(r"\n  - package-ecosystem: ", open(sys.argv[1]).read())[1:]:
    name = block.split('"')[1]
    if '      - "skip-release"' not in block: print(name + ": merging its updates would publish")
PY
check "merging an update of dependabot's publishes nothing, whatever it updates: a release is decided, not a side effect" "$(cat "$tmp/out")"

# quic-go: --repin moves the commit to the newest, and only that line
git init -q "$tmp/up"; git -C "$tmp/up" -c user.name=t -c user.email=t@example.invalid commit -q --allow-empty -m one
cp .github/scripts/build-quic-go-interop.sh "$tmp/build.sh"
QUIC_GO_REPO="$tmp/up" bash "$tmp/build.sh" --repin
check "build-quic-go-interop.sh --repin takes quic-go's newest commit" "$([ "$(bash "$tmp/build.sh" --commit)" = "$(git -C "$tmp/up" rev-parse HEAD)" ] && [ "$(diff .github/scripts/build-quic-go-interop.sh "$tmp/build.sh" | grep -c '^>')" = 1 ] || echo "$(bash "$tmp/build.sh" --commit)")"
QUIC_GO_REPO="$tmp/nowhere" bash "$tmp/build.sh" --repin >/dev/null 2>&1 && gone="exit 0" || gone=""
check "--repin without an answer fails" "$gone"
check "the weekly workflow moves it" "$(grep -q 'build-quic-go-interop.sh --repin' .github/workflows/quic-interop-peer-pins.yaml || echo missing)"

echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
