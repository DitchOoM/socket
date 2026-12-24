#!/usr/bin/env bash
# .github/scripts/netns-run.sh: a command runs in a network namespace of its own with its loopback up; a host that refuses namespaces
# makes it exit 75 and run nothing (or, with --optional, run on the host's network with a warning); the command's exit status is the
# script's. The namespace tools are replaced by stubs here, so the test is the same on every host; on a Linux host that allows
# namespaces the real ones are tried as well.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
script="${NETNS_RUN:-$here/../netns-run.sh}"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
pass=0 fail=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; fail=$((fail + 1)); fi; }

# A stub `unshare` that accepts the namespace flags and runs what follows (the namespace itself cannot be made here), or refuses.
mkdir -p "$tmp/allow" "$tmp/refuse" "$tmp/noip"
cat > "$tmp/allow/unshare" <<'STUB'
#!/bin/sh
while [ "${1#-}" != "$1" ]; do shift; done
exec "$@"
STUB
cat > "$tmp/allow/ip" <<'STUB'
#!/bin/sh
echo "ip $*" >> "$STUB_LOG"
STUB
cat > "$tmp/refuse/unshare" <<'STUB'
#!/bin/sh
echo "unshare: unshare failed: Operation not permitted" >&2
exit 1
STUB
cp "$tmp/allow/unshare" "$tmp/noip/unshare"
cat > "$tmp/noip/ip" <<'STUB'
#!/bin/sh
exit 2
STUB
chmod +x "$tmp"/*/unshare "$tmp"/*/ip

run() { # <stub dir> <args...>
  local dir="$1"; shift
  : > "$tmp/log"
  STUB_LOG="$tmp/log" PATH="$dir:$PATH" "$script" "$@" > "$tmp/out" 2>&1
  echo $?
}

rc="$(run "$tmp/allow" sh -c 'echo ran >> "$STUB_LOG"; exit 0')"
check "the command runs after the loopback was brought up (exit $rc)" "$([ "$rc" = 0 ] && [ "$(tr '\n' ' ' < "$tmp/log")" = "ip link set lo up ran " ] && echo 0 || echo 1)"

rc="$(run "$tmp/allow" sh -c 'exit 7')"
check "the command's own exit status comes back ($rc)" "$([ "$rc" = 7 ] && echo 0 || echo 1)"

rc="$(run "$tmp/refuse" sh -c 'echo ran >> "$STUB_LOG"')"
check "a host that refuses namespaces: exit 75 and nothing run ($rc)" "$([ "$rc" = 75 ] && [ ! -s "$tmp/log" ] && grep -q NETNS-REFUSED "$tmp/out" && echo 0 || echo 1)"

rc="$(run "$tmp/refuse" --optional sh -c 'echo ran >> "$STUB_LOG"; exit 3')"
check "--optional on a refusing host: warns, runs on the host, keeps the exit status ($rc)" "$([ "$rc" = 3 ] && [ "$(cat "$tmp/log")" = ran ] && grep -q NETNS-NOT-USED "$tmp/out" && echo 0 || echo 1)"

rc="$(run "$tmp/noip" sh -c 'echo ran >> "$STUB_LOG"')"
check "no loopback inside: exit 76 and nothing run ($rc)" "$([ "$rc" = 76 ] && [ ! -s "$tmp/log" ] && echo 0 || echo 1)"

rc="$(run "$tmp/allow")"
check "no command: usage, exit 64 ($rc)" "$([ "$rc" = 64 ] && echo 0 || echo 1)"

# Inside the namespace the caller is root and Java would take /root: the caller's home and Gradle home go in explicitly.
rc="$(HOME=/home/runner GRADLE_USER_HOME= run "$tmp/allow" sh -c 'echo "$HOME|$GRADLE_USER_HOME|$GRADLE_OPTS" > "$STUB_LOG.env"')"
check "the caller's HOME, GRADLE_USER_HOME (default under HOME) and -Duser.home reach the command ($(cat "$tmp/log.env"))" \
  "$([ "$(cat "$tmp/log.env")" = "/home/runner|/home/runner/.gradle|-Duser.home=/home/runner" ] && echo 0 || echo 1)"

rc="$(HOME=/home/runner GRADLE_USER_HOME=/cache/g GRADLE_OPTS=-Xmx1g run "$tmp/allow" sh -c 'echo "$HOME|$GRADLE_USER_HOME|$GRADLE_OPTS" > "$STUB_LOG.env"')"
check "a GRADLE_USER_HOME and GRADLE_OPTS of the caller are kept ($(cat "$tmp/log.env"))" \
  "$([ "$(cat "$tmp/log.env")" = "/home/runner|/cache/g|-Xmx1g -Duser.home=/home/runner" ] && echo 0 || echo 1)"

# The real tools, where this host has them and allows them: the namespace holds the loopback and nothing else.
if [ "$(uname -s)" = Linux ] && unshare -r -n true 2> /dev/null && command -v ip > /dev/null; then
  out="$("$script" ip -o link show 2>&1)"
  check "a real namespace holds only its loopback" "$([ "$(printf '%s\n' "$out" | wc -l | tr -d ' ')" = 1 ] && printf '%s' "$out" | grep -q ': lo:' && echo 0 || echo 1)"
else
  echo "skip: no unprivileged namespaces on this host (the stubs above hold the logic)"
fi

echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]
