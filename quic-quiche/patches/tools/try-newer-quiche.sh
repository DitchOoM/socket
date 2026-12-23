#!/usr/bin/env bash
# Tries the patch series on another quiche tag: clones it, applies every patch for each library, and lists the patches that
# do not apply. Changes nothing in this repository.
#
#   try-newer-quiche.sh <tag> [workdir]        e.g. try-newer-quiche.sh 0.30.2
#
# A patch listed as failed needs refitting by hand (README.md); patches after it may fail only because of it.
set -euo pipefail
tag="${1:?usage: try-newer-quiche.sh <tag> [workdir]}"
work="${2:-$(mktemp -d)}"
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
status=0
for library in production sim diag; do
  tree="$work/quiche-$tag-$library"
  rm -rf "$tree"
  git clone --quiet --depth 1 --branch "$tag" https://github.com/cloudflare/quiche.git "$tree"
  echo "== $library: quiche $tag in $tree"
  "$here/apply.sh" "$tree" "$library" --keep-going 2>&1 | grep -v '^applied' || status=1
done
exit "$status"
