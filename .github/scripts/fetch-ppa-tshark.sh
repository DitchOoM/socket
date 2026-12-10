#!/usr/bin/env bash
# Downloads the wireshark-dev/stable PPA's tshark .debs for Ubuntu 24.04 (noble) into $1, for the
# interop cells to install from a run artifact (quic-interop-gate.yaml).
#
# The rebind cells need the PPA's tshark. Ubuntu's own 4.2 dissector cannot follow a rebound path, so
# every our-server rebind cell fails with "did not contain a PATH_CHALLENGE" (run 44069038229).
#
# Why the files come from the Launchpad API and file server instead of the PPA's apt archive:
# On 2026-11-23, from 13:57 UTC onward, ppa.launchpadcontent.net answered 503 on every IP it served from.
# Each of the gate's ~35 cells did its own add-apt-repository + apt-get update against it, so every cell
# failed before running a single test (run 45187417720). During the same outage, api.launchpad.net and
# launchpadlibrarian.net served the identical .debs. Fetching once per run, here, also ends the burst of
# 35 simultaneous add-apt-repository calls, which Launchpad sometimes answered with 500
# (GPGKeyTemporarilyNotFoundError).
#
# Only the PPA's own packages are fetched. Every other dependency (libc6, libglib2.0, libpcap, ...) comes
# from Ubuntu's archive when the cell runs `apt-get install ./*.deb`.
#
# LAST_GOOD, when set, is a directory an earlier run's files were restored into. If its VERSION is the one
# published now, nothing is downloaded; if Launchpad fails, or takes longer than BUDGET (run 48021559361: 502s and
# 120 s stalls until the job's limit, which skipped every interop cell), its files are used as they are.
set -euo pipefail

if [ "${LAST_GOOD_TRIED:-}" != 1 ]; then
  out=${1:?usage: fetch-ppa-tshark.sh <output dir>}
  if LAST_GOOD_TRIED=1 timeout "${BUDGET:-8m}" "$0" "$@"; then exit 0; fi
  if [ -s "${LAST_GOOD:-/nonexistent}/VERSION" ]; then
    echo "::warning title=PPA tshark::Launchpad failed; using the cached $(cat "$LAST_GOOD/VERSION")"
    rm -rf "$out"
    cp -R "$LAST_GOOD" "$out"
    exit 0
  fi
  echo "::error title=PPA tshark::Launchpad failed and no earlier run's files are cached"
  exit 1
fi

out=${1:?usage: fetch-ppa-tshark.sh <output dir>}
series=${SERIES:-noble}
arch=${ARCH:-$(dpkg --print-architecture)}
api=https://api.launchpad.net/devel
ppa="$api/~wireshark-dev/+archive/ubuntu/stable"
# tshark and the PPA-built packages it depends on (tshark's and wireshark-common's Depends, 4.6.x).
# The library sonames are matched by a prefix, so a soname bump in a later release (libwireshark19 ->
# libwireshark20) still resolves. A package this list misses makes the install below fail loudly,
# because apt cannot find a version new enough in Ubuntu's archive.
wanted='^(tshark|wireshark-common|libwireshark-data|libwireshark[0-9]+|libwiretap[0-9]+|libwsutil[0-9]+)_'

fetch() { curl -fsSL --max-time 120 --retry 6 --retry-all-errors --retry-delay 15 "$@"; }

# The newest published source whose binaries for $arch are all built. Launchpad publishes a source before its
# builds finish: run 48612728319 found 4.6.10 ~ppa2 published with 0 of its 6 amd64 packages, and failed. While a
# new version builds, the version it replaces (now Superseded) still serves its packages, so that one is used.
binaries_of() {
  fetch "$1?ws.op=binaryFileUrls" \
    | jq -r --arg arch "$arch" --arg re "$wanted" \
        '.[] | select(endswith("_\($arch).deb") or endswith("_all.deb")) | select(split("/") | last | test($re))'
}
version=
for status in Published Superseded; do
  sources=$(fetch "$ppa?ws.op=getPublishedSources&source_name=wireshark&exact_match=true&status=$status&distro_series=$api/ubuntu/$series")
  # Newest first, at most three of each status: a version older than that is not worth testing against.
  while IFS=$'\t' read -r candidate link; do
    [ -n "$candidate" ] || continue
    mapfile -t urls < <(binaries_of "$link")
    if [ "${#urls[@]}" -ge 6 ]; then
      version=$candidate
      break 2
    fi
    echo "wireshark $candidate ($status) has ${#urls[@]} of the 6 PPA packages for $arch built: skipped"
  done < <(jq -r '.entries | sort_by(.date_published) | reverse | .[:3][] | "\(.source_package_version)\t\(.self_link)"' <<<"$sources")
done
if [ -z "$version" ]; then
  echo "::error title=PPA tshark::no published or recently superseded wireshark for $series has all 6 packages for $arch"
  exit 1
fi
echo "wireshark-dev PPA: using wireshark $version for $series"

if [ "$(cat "${LAST_GOOD:-/nonexistent}/VERSION" 2>/dev/null)" = "$version" ]; then
  echo "the cached files are that version: nothing to download"
  rm -rf "$out"
  cp -R "$LAST_GOOD" "$out"
  exit 0
fi

mkdir -p "$out"
for url in "${urls[@]}"; do
  file="$out/$(basename "$url")"
  fetch -o "$file" "$url"
  got=$(dpkg-deb -f "$file" Version)
  if [ "$got" != "$version" ]; then
    echo "::error title=PPA tshark::$(basename "$url") is version '$got', expected $version"
    exit 1
  fi
  echo "  $(basename "$url") ($(du -k "$file" | cut -f1) KB)"
done
echo "$version" >"$out/VERSION"
