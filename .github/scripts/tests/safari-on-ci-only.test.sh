#!/usr/bin/env bash
# Whoever runs the Safari lane by hand keeps their Safari: off a CI runner neither script opens, ends or prepares anything. The commands that could are
# replaced by ones that leave a mark.
set -euo pipefail
cd "$(dirname "$0")/../../.."
tmp="$(mktemp -d)"
trap 'rm -rf "${tmp:?}"' EXIT
mkdir "$tmp/bin" "$tmp/work"
for command in open xcrun screencapture caffeinate log; do
  printf '#!/bin/sh\necho "%s $*" >> "%s"\n' "$command" "$tmp/marks" >"$tmp/bin/$command"
  chmod +x "$tmp/bin/$command"
done
fail=0
refused() { # <what> <command>...
  local what="$1" status=0
  shift
  env -u GITHUB_ACTIONS PATH="$tmp/bin:$PATH" JAVA_HOME="$tmp" WT_WORK="$tmp/work" "$@" >"$tmp/out" 2>&1 || status=$?
  if [ "$status" != 0 ] && grep -q "it runs on a CI runner only" "$tmp/out" && [ ! -e "$tmp/marks" ]; then echo "ok: $what"; else
    echo "FAIL: $what (exit $status)"
    cat "$tmp/out" "$tmp/marks" 2>/dev/null || true
    fail=1
  fi
}
for safari in macos ios; do
  for command in boot prepare "open http://localhost:1/" close finish; do
    # shellcheck disable=SC2086 # a command and its argument
    refused "safari.sh $command, $safari" env WT_SAFARI="$safari" bash webtransport/scripts/safari.sh $command
  done
  refused "browser-interop.sh in safari-$safari" env WT_BROWSERS="safari-$safari" bash webtransport/scripts/browser-interop.sh
done
exit "$fail"
