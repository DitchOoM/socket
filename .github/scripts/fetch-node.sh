#!/usr/bin/env bash
# Downloads one Node release (linux-x64 tarball) from nodejs.org, checks its SHA-256 against the pinned value and unpacks it.
#
#   fetch-node.sh <version, e.g. 20.16.0> <sha256 of node-v<version>-linux-x64.tar.gz> <destination dir>
#
# Prints the path of the node binary on stdout (and nothing else there). Every failure names what failed and exits non-zero.
# Replaces `npm install node@<version>`: npm 11 does not run the dependency's preinstall (the package's installer of its
# platform binary) without an allowScripts approval, prints one warning line and installs no binary at all, which that step's
# `>/dev/null` hid (run 51046758225: "line 7: : command not found").
set -euo pipefail
version="${1:?node version}"
want="${2:?sha256 of the tarball}"
dest="${3:?destination dir}"
name="node-v${version}-linux-x64"
url="${NODE_DIST_URL:-https://nodejs.org/dist}/v${version}/${name}.tar.gz"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
curl -fsSL --retry 5 --retry-all-errors -o "$tmp/node.tar.gz" "$url" \
  || { echo "::error::fetch-node: could not download $url" >&2; exit 1; }
got="$( (sha256sum "$tmp/node.tar.gz" 2> /dev/null || shasum -a 256 "$tmp/node.tar.gz") | awk '{print $1}')"
if [ "$got" != "$want" ]; then
  echo "::error::fetch-node: $url has SHA-256 $got, the pinned value is $want" >&2
  exit 1
fi
mkdir -p "$dest"
tar -xzf "$tmp/node.tar.gz" -C "$dest" \
  || { echo "::error::fetch-node: $url is not a tar.gz archive" >&2; exit 1; }
bin="$dest/$name/bin/node"
if [ ! -x "$bin" ]; then
  echo "::error::fetch-node: the archive has no executable $name/bin/node; it holds: $(ls "$dest" | head -5 | tr '\n' ' ')" >&2
  exit 1
fi
shown="$("$bin" --version)" || { echo "::error::fetch-node: $bin does not run" >&2; exit 1; }
[ "$shown" = "v$version" ] || { echo "::error::fetch-node: $bin says $shown, expected v$version" >&2; exit 1; }
echo "$bin"
