#!/usr/bin/env bash
# Builds BoGo's runner and our launcher from the BoringSSL commit the stack ships (the pin below), into <out dir>.
#   tcp/bogo/build-runner.sh <out dir>        prints <out dir>/runner.test, <out dir>/launcher and <out dir>/resources
# The source is fetched by commit id (content addressed: a different tree cannot answer to it) into <out dir>/src, which must
# not hold anything else. Needs git, Go 1.19+ and the Go module proxy once for golang.org/x/crypto. Nothing is installed.
# One change is made to the fetched runner (runner-test-name.patch): it tells the shim the test's name (-bogo-test-name), so a result
# and the reason a test was skipped can be joined. The checkout is reset to the pin before it, so nothing else of it differs.
set -euo pipefail
PIN=44b3df6f03d85c901767250329c571db405122d5
out=${1:?out dir}
here=$(cd "$(dirname "$0")" && pwd)
mkdir -p "$out"
out=$(cd "$out" && pwd)
if [ ! -d "$out/src/.git" ]; then
  git init -q "$out/src"
  git -C "$out/src" remote add origin https://github.com/google/boringssl.git
fi
git -C "$out/src" fetch -q --depth 1 origin "$PIN"
git -C "$out/src" checkout -q --force --detach "$PIN"
test "$(git -C "$out/src" rev-parse HEAD)" = "$PIN"
git -C "$out/src" apply "$here/runner-test-name.patch"
run="$out/src/src/ssl/test/runner"
test -f "$run/runner.go"
# readonly: go.mod and go.sum are the pinned commit's, so the one module the runner needs is the one its go.sum names.
(cd "$out/src/src" && GOFLAGS=-mod=readonly GOPATH="$out/gopath" go test -c -o "$out/runner.test" ./ssl/test/runner)
(cd "$here/launcher" && GOFLAGS= go build -o "$out/launcher" main.go)
ln -sfn "$run" "$out/resources"
echo "$PIN" >"$out/pin"
echo "runner: $out/runner.test  launcher: $out/launcher  resources: $out/resources  boringssl: $PIN"
