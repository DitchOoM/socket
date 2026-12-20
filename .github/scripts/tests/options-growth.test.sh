#!/usr/bin/env bash
#
# scripts/OptionsGrowthCheck.java: its selftest grows an options type by a field under a caller built against the old one and
# the caller still runs (a public-constructor control breaks), the committed ABI dumps of every covered options type have no
# public constructor, copy or componentN, and on a copy of a dump the check fails, naming the type, when one regains a
# constructor or a copy.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
check="$root/scripts/OptionsGrowthCheck.java"
fail=0

out="$(java "$check" --selftest 2>&1)" || { echo "FAIL: selftest"; echo "$out"; exit 1; }
out="$(java "$check" "$root" 2>&1)" || { echo "FAIL: the real dumps"; echo "$out"; exit 1; }

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
for rel in tcp/api/macos/jvm/tcp.api udp/api/macos/jvm/udp.api api/macos/jvm/socket.api http1/api/macos/jvm/http1.api http-core/api/macos/jvm/http-core.api io/api/macos/jvm/io.api; do
  mkdir -p "$tmp/$(dirname "$rel")"; cp "$root/$rel" "$tmp/$rel"
done

# A covered type that regains a public constructor.
sed -i.bak 's|^public final class com/ditchoom/tcp/TcpOptions {|&\n\tpublic fun <init> (I)V|' "$tmp/tcp/api/macos/jvm/tcp.api"
out="$(java "$check" "$tmp" 2>&1)"; got=$?
if [ "$got" != 1 ] || ! grep -qF "com/ditchoom/tcp/TcpOptions has public fun <init>" <<<"$out"; then
  echo "FAIL: a regained constructor was not caught (exit $got)"; echo "$out"; fail=1
fi
cp "$root/tcp/api/macos/jvm/tcp.api" "$tmp/tcp/api/macos/jvm/tcp.api"

# A covered type that regains copy.
sed -i.bak 's|^public final class com/ditchoom/udp/ShareLimits {|&\n\tpublic final fun copy (I)Lcom/ditchoom/udp/ShareLimits;|' "$tmp/udp/api/macos/jvm/udp.api"
out="$(java "$check" "$tmp" 2>&1)"; got=$?
if [ "$got" != 1 ] || ! grep -qF "com/ditchoom/udp/ShareLimits has public final fun copy" <<<"$out"; then
  echo "FAIL: a regained copy was not caught (exit $got)"; echo "$out"; fail=1
fi
cp "$root/udp/api/macos/jvm/udp.api" "$tmp/udp/api/macos/jvm/udp.api"

# A new options type in a dump that is not covered.
sed -i.bak 's|^public final class com/ditchoom/tcp/TcpOptions {|public final class com/ditchoom/tcp/ProbeOptions {\n}\n\n&|' "$tmp/tcp/api/macos/jvm/tcp.api"
out="$(java "$check" "$tmp" 2>&1)"; got=$?
if [ "$got" != 1 ] || ! grep -qF "ProbeOptions is named like an options type and is not covered" <<<"$out"; then
  echo "FAIL: an uncovered options type was not caught (exit $got)"; echo "$out"; fail=1
fi

[ "$fail" = 0 ] && echo "PASS options-growth"
exit "$fail"
