#!/usr/bin/env bash
#
# The default-roots check is green for this repository and turns red on a planted call in Kotlin, C, Rust or an added patch line; it
# stays green for a removed patch line, a comment, an import and TCP's one call for the system's own trust. The build's own look at the
# patched quiche names the same loaders.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../default-roots-check.sh"
root="$(cd "$here/../../.." && pwd)"
pass=0
fail=0

check() { # <name> <expected-exit> <needle>
  if [ "$RC" != "$2" ] || ! grep -qF -- "$3" <<<"$OUT"; then
    echo "FAIL: $1 — expected exit $2 and '$3', got exit $RC"; echo "$OUT" | sed 's/^/    /'
    fail=$((fail + 1)); return
  fi
  echo "ok: $1"; pass=$((pass + 1))
}

OUT="$(bash "$script" "$root" 2>&1)"; RC=$?
check "this repository loads no default roots by a call" 0 "ok:"

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
git -C "$tmp" init -q
run() { OUT="$(bash "$script" "$tmp" 2>&1)"; RC=$?; }
planted() { # <name> <file> <text>
  mkdir -p "$(dirname "$tmp/$2")"; printf '%s\n' "$3" >"$tmp/$2"; run; check "$1" 1 "$2:1:"; rm "$tmp/$2"
}

run; check "an empty repository is clean" 0 "ok:"
planted "a call in Kotlin" a/A.kt '    SSL_CTX_set_default_verify_paths(context)'
planted "a call in C" a/a.c 'X509_STORE_set_default_paths(store);'
planted "Windows's store in Rust" a/a.rs 'let s = CertOpenSystemStoreA(0, root);'
planted "a line a patch adds" quic-quiche/patches/9.patch '+            ctx.load_ca_certs()?;'

mkdir -p "$tmp/quic-quiche/patches" "$tmp/tcp/src/linuxMain/kotlin/com/ditchoom/tcp" "$tmp/a"
echo '-            ctx.load_ca_certs()?;' >"$tmp/quic-quiche/patches/9.patch"
printf 'import x.SSL_CTX_set_default_verify_paths\n// SSL_CTX_set_default_verify_paths is not called\n' >"$tmp/a/B.kt"
tcp="$tmp/tcp/src/linuxMain/kotlin/com/ditchoom/tcp/LinuxServerTls.kt"
printf 'import x.SSL_CTX_set_default_verify_paths\n  if (SSL_CTX_set_default_verify_paths(c) == 1) return\n' >"$tcp"
run; check "a removed line, an import, a comment and TCP's one call are clean" 0 "ok:"
echo '  SSL_CTX_set_default_verify_paths(c)' >>"$tcp"
run; check "a second call in a TCP file" 1 "LinuxServerTls.kt:3:"

# The build's own look at the patched quiche.
OUT="$(grep -A3 'val quicheDefaultRootLoaders' "$root/quic-quiche/build.gradle.kts")"; RC=$?
for word in set_default_verify_paths CertOpenSystemStore load_ca_certs; do check "the build looks for $word in the patched quiche" 0 "$word"; done

echo "$pass passed, $fail failed"
[ "$fail" = 0 ]
