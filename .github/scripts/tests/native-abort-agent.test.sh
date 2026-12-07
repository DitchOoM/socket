#!/usr/bin/env bash
#
# Tests for native-abort-agent.sh: the jar names its premain class, its entry loads on Java 17 (class version 61) and its
# reporter needs 22 (66); off Windows it installs nothing and says nothing; on a JVM that claims Windows but has no
# msvcrt (this host) it says why it installed nothing and the JVM runs on.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
pass=0
fail=0
check() { # <name> <condition result 0|1> [detail]
  if [ "$2" -eq 0 ]; then pass=$((pass + 1)); else fail=$((fail + 1)); printf 'FAIL %s\n%s\n' "$1" "${3:-}"; fi
}

java_bin="${JAVA_HOME:+$JAVA_HOME/bin/}java"
if ! "$java_bin" -version 2>&1 | grep -qE 'version "(2[2-9]|[3-9][0-9])'; then
  echo "skip: native-abort-agent.test.sh needs a JDK 22+ (JAVA_HOME or PATH)"
  exit 0
fi

out="$("$here/../native-abort-agent.sh" "$tmp/agent.jar" 2>&1)"
check "builds" $? "$out"
unzip -p "$tmp/agent.jar" META-INF/MANIFEST.MF | grep -q '^Premain-Class: NativeAbortAgent'
check "manifest names the premain class" $?
version() { unzip -p "$tmp/agent.jar" "$1" | head -c 8 | tail -c 1 | od -An -tu1 | tr -d ' \n'; }
v17=$(version NativeAbortAgent.class)
v22=$(version NativeAbortHandler.class)
is() { if [ "$1" = "$2" ]; then echo 0; else echo 1; fi; }
check "the entry loads on Java 17" "$(is "$v17" 61)" "$v17"
check "the reporter is Java 22" "$(is "$v22" 66)" "$v22"

out="$("$java_bin" -javaagent:"$tmp/agent.jar=$tmp/logs" -version 2>&1)"
rc=$?
[ $rc -eq 0 ] && ! grep -q 'native-abort-agent' <<<"$out"
check "off Windows: silent and harmless" $? "$out"

out="$("$java_bin" -Dos.name='Windows 11' -javaagent:"$tmp/agent.jar=$tmp/logs" -version 2>&1)"
rc=$?
[ $rc -eq 0 ] && grep -qE '\[native-abort-agent\] (the abort\(\) reporter could not be installed|msvcrt has no signal)' <<<"$out"
check "a Windows JVM without msvcrt says why and runs on" $? "$out"

if [ "$fail" -ne 0 ]; then
  echo "$fail failed, $pass passed"
  exit 1
fi
echo "ok: $pass checks"
