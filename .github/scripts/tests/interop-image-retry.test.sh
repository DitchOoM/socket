#!/usr/bin/env bash
# http3/docker-interop/build-image.sh with a fake `docker`: a download that fails is tried again, three failures end red, and both peers use it.
set -uo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"; dir="$root/http3/docker-interop"
fx="$(mktemp -d)"; trap 'rm -rf "$fx"' EXIT
pass=0 fail=0
check() { if [ "$2" -eq 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; fail=$((fail + 1)); fi; }
printf '%s\n' '#!/usr/bin/env bash' 'n=$(($(cat "$FX/n") + 1)); echo "$n" >"$FX/n"; echo "$*" >"$FX/args"; [ "$n" -gt "$BAD" ]' >"$fx/docker"; chmod +x "$fx/docker"
build() { echo 0 >"$fx/n"; FX="$fx" BAD="$1" DOCKER_BUILD_BACKOFF=0 PATH="$fx:$PATH" "$dir/build-image.sh" an-image a/folder >/dev/null 2>&1; rc=$?; }
build 0; check "built at once: one call" "$([ $rc -eq 0 ] && [ "$(cat "$fx/n")" = 1 ] && [ "$(cat "$fx/args")" = "build -t an-image a/folder" ] && echo 0 || echo 1)"
build 2; check "two failed downloads: the third builds" "$([ $rc -eq 0 ] && [ "$(cat "$fx/n")" = 3 ] && echo 0 || echo 1)"
build 9; check "three failures: red" "$([ $rc -eq 1 ] && [ "$(cat "$fx/n")" = 3 ] && echo 0 || echo 1)"
check "no peer builds its image past it" "$(grep -lE '^docker build' "$dir"/run-*.sh | wc -l | tr -d ' ')"
echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
