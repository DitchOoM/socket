#!/usr/bin/env bash
#
# Nothing of ours loads a TLS library's default roots (its compiled-in file and folder, or Windows's certificate store) by a call:
# such a call adds them beside the authorities an application named. A default is loaded by path, and only where none is named.
#
#   default-roots-check.sh [root]
#
# Looks at the Kotlin, C, Rust and cinterop files git tracks or would track, and at the lines the quiche patches add. The build looks
# at the patched quiche itself (applyQuichePatches in quic-quiche/build.gradle.kts).
# TCP on native Linux has one such call in each of the two files below, taken only for the system's own trust and only when no
# distribution's file was there: one more in either is red too.
# Exit 0: none. Exit 1: the lines are listed. Exit 2: not a git repository.
set -uo pipefail

root="${1:-.}"
git -C "$root" rev-parse --is-inside-work-tree >/dev/null 2>&1 || { echo "default-roots-check: $root is not a git work tree"; exit 2; }

loaders='set_default_verify_(paths|file|dir|store)|X509_STORE_set_default_paths|X509_STORE_load_system|CertOpen(System)?Store|load_ca_certs'
allowed='tcp/src/linuxMain/kotlin/com/ditchoom/tcp/LinuxTlsContexts.kt
tcp/src/linuxMain/kotlin/com/ditchoom/tcp/LinuxServerTls.kt'

found="$(git -C "$root" grep --untracked -n -E "$loaders" -- '*.kt' '*.kts' '*.c' '*.h' '*.cpp' '*.m' '*.def' '*.rs' ':!quic-quiche/build.gradle.kts' 2>/dev/null |
  grep -vE '^[^:]+:[0-9]+:(import |[[:space:]]*(//|\*|/\*))')"
while IFS= read -r file; do
  mine="$(grep -F "$file:" <<<"$found")"
  [ "$(grep -c . <<<"$mine")" = 1 ] && found="$(grep -vF "$file:" <<<"$found")"
done <<<"$allowed"
added="$(git -C "$root" grep --untracked -n -E "^\+.*($loaders)" -- '*.patch' 2>/dev/null)"

lines="$(printf '%s\n%s\n' "$found" "$added" | grep .)"
if [ -z "$lines" ]; then
  echo "ok: no call loads a TLS library's default roots"
  exit 0
fi
echo "$lines"
echo "FAIL: load the default roots by path, and only where the application names no authority (DefaultTrustAnchors.*.kt)."
exit 1
