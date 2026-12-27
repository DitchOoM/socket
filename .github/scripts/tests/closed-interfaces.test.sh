#!/usr/bin/env bash
#
# scripts/ClosedInterfacesCheck.java: its selftest, the real tree is clean, and a copy of the production source sets fails, naming the
# interface, when a public open interface is planted, when an allow-list line goes stale, and (when the commit is in this clone) on the
# sources from before the interfaces were closed.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
check="$root/scripts/ClosedInterfacesCheck.java"
fail=0

out="$(java "$check" --selftest 2>&1)" || { echo "FAIL: selftest"; echo "$out"; exit 1; }
out="$(java "$check" "$root" 2>&1)" || { echo "FAIL: the real tree"; echo "$out"; exit 1; }

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
modules="quic http3 webtransport tcp udp http http-core http1 http2 io sans-io"
for m in $modules; do
  mkdir -p "$tmp/$m/src"
  for set in "$root/$m"/src/*Main; do cp -R "$set" "$tmp/$m/src/$(basename "$set")"; done
done
mkdir -p "$tmp/scripts"; cp "$root/scripts/open-interfaces.txt" "$tmp/scripts/"

printf '\ninterface PlantedOpen {\n    fun f()\n}\n' >> "$tmp/webtransport/src/commonMain/kotlin/com/ditchoom/webtransport/WebTransportStreams.kt"
out="$(java "$check" "$tmp" 2>&1)"; got=$?
if [ "$got" != 1 ] || ! grep -qF "public interface PlantedOpen is open to implementers" <<<"$out"; then
  echo "FAIL: a planted open interface was not caught (exit $got)"; echo "$out"; fail=1
fi
cp "$root/webtransport/src/commonMain/kotlin/com/ditchoom/webtransport/WebTransportStreams.kt" "$tmp/webtransport/src/commonMain/kotlin/com/ditchoom/webtransport/WebTransportStreams.kt"

echo "RetiredName an app implements it" >> "$tmp/scripts/open-interfaces.txt"
out="$(java "$check" "$tmp" 2>&1)"; got=$?
if [ "$got" != 1 ] || ! grep -qF "RetiredName is not an open public interface any more" <<<"$out"; then
  echo "FAIL: a stale allow-list line was not caught (exit $got)"; echo "$out"; fail=1
fi

old=eba570a0a7
if git -C "$root" cat-file -e "$old^{commit}" 2>/dev/null; then
  rm -rf "$tmp/old"; mkdir -p "$tmp/old/scripts"
  git -C "$root" archive "$old" $(for m in $modules; do echo "$m/src/commonMain"; done) | tar -x -C "$tmp/old"
  cp "$root/scripts/open-interfaces.txt" "$tmp/old/scripts/"
  out="$(java "$check" "$tmp/old" 2>&1)"; got=$?
  if [ "$got" != 1 ] || ! grep -qF "public interface TcpConnection is open to implementers" <<<"$out"; then
    echo "FAIL: the sources before the closing were not caught (exit $got)"; echo "$out"; fail=1
  fi
fi

[ "$fail" = 0 ] && echo "closed-interfaces: ok"
exit "$fail"
