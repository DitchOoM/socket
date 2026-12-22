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
for rel in tcp/api/macos/jvm/tcp.api udp/api/macos/jvm/udp.api api/macos/jvm/socket.api http1/api/macos/jvm/http1.api http-core/api/macos/jvm/http-core.api io/api/macos/jvm/io.api quic/api/macos/jvm/quic.api http3/api/macos/jvm/http3.api webtransport/api/macos/jvm/webtransport.api http2/api/macos/jvm/http2.api http/api/macos/jvm/http.api; do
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

# The QUIC, HTTP/3 and HTTP/2 types: a regained constructor or copy on a converted type, and a planted constructor on each other dump.
for plant in "quic/api/macos/jvm/quic.api|com/ditchoom/quic/tuning/FlowControl|public fun <init> (I)V" \
             "quic/api/macos/jvm/quic.api|com/ditchoom/quic/QuicAbortCodes|public final fun copy (I)Lcom/ditchoom/quic/QuicAbortCodes;" \
             "http3/api/macos/jvm/http3.api|com/ditchoom/http/h3/webtransport/WebTransportLimits|public fun <init> (I)V" \
             "webtransport/api/macos/jvm/webtransport.api|com/ditchoom/webtransport/WebTransportOptions|public final fun component1 ()I" \
             "http2/api/macos/jvm/http2.api|com/ditchoom/http/h2/H2Settings|public fun <init> (I)V" \
             "http/api/macos/jvm/http.api|com/ditchoom/http/client/PoolLimits|public fun <init> (I)V"; do
  IFS='|' read -r rel type member <<<"$plant"
  sed -i.bak "s|^public final class $type {|&\\n\\t$member|" "$tmp/$rel"
  out="$(java "$check" "$tmp" 2>&1)"; got=$?
  if [ "$got" != 1 ] || ! grep -qF "$type has $member" <<<"$out"; then
    echo "FAIL: a planted member on $type was not caught (exit $got)"; echo "$out"; fail=1
  fi
  cp "$root/$rel" "$tmp/$rel"
done

# A dump nobody listed is scanned: a module added later, and a class only the klib dump holds (Apple, JS or native).
mkdir -p "$tmp/newmod/api/macos/jvm"
printf 'public final class com/ditchoom/newmod/NewOptions {\n}\n' > "$tmp/newmod/api/macos/jvm/newmod.api"
out="$(java "$check" "$tmp" 2>&1)"; got=$?
if [ "$got" != 1 ] || ! grep -qF "com/ditchoom/newmod/NewOptions is named like an options type" <<<"$out"; then
  echo "FAIL: an options type in a new module's dump was not caught (exit $got)"; echo "$out"; fail=1
fi
rm -rf "$tmp/newmod"
mkdir -p "$tmp/tcp/api/macos"
printf 'final class com.ditchoom.tcp/NativeOnlyConfig { // com.ditchoom.tcp/NativeOnlyConfig|null[0]\n}\n' > "$tmp/tcp/api/macos/tcp.klib.api"
out="$(java "$check" "$tmp" 2>&1)"; got=$?
if [ "$got" != 1 ] || ! grep -qF "com/ditchoom/tcp/NativeOnlyConfig is named like an options type" <<<"$out"; then
  echo "FAIL: an options type only the klib dump holds was not caught (exit $got)"; echo "$out"; fail=1
fi
rm -f "$tmp/tcp/api/macos/tcp.klib.api"

[ "$fail" = 0 ] && echo "PASS options-growth"
exit "$fail"
