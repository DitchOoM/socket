#!/usr/bin/env bash
# Applies the quiche patch series (quic-quiche/patches/series) to a quiche source tree, with plain `git apply`:
# a hunk that does not match exactly (context and all, no fuzz) fails the patch.
#
#   apply.sh <quiche-tree> [production|sim|diag] [--keep-going] [--before <patch-file>]
#
# <quiche-tree> is an unpatched checkout of the quiche tag. The flavour picks the files:
# diag/ ones only for `diag`; the second column of `series` says which libraries a file is for (default: production). Stops at the first patch that
# fails; with --keep-going it goes on and lists every patch that failed (a later patch can fail only because an
# earlier one did: they edit the same functions, see each file's `Order:` line).
# --before <file> stops just before that file of the series (to edit it, see ../README.md).
# This is the same series, in the same order, that quic-quiche/build.gradle.kts applies.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
tree=""
flavour=production
keep=false
before=
want_before=false
for arg in "$@"; do
  if [ "$want_before" = true ]; then before="$arg"; want_before=false; continue; fi
  case "$arg" in
    --before) want_before=true ;;
    production | sim | diag) flavour="$arg" ;;
    --keep-going) keep=true ;;
    -*) echo "unknown option: $arg" >&2; exit 2 ;;
    *) tree="$arg" ;;
  esac
done
[ -d "$tree" ] || { echo "usage: apply.sh <quiche-tree> [production|sim|diag] [--keep-going]" >&2; exit 2; }
tree="$(cd "$tree" && pwd)"

# Never let git walk up out of the tree into an enclosing repository.
export GIT_CEILING_DIRECTORIES="$(dirname "$tree")"
if [ -e "$tree/.git" ]; then export GIT_DIR="$tree/.git" GIT_WORK_TREE="$tree"; fi

failed=()
count=0
# The upstream guards first, on the untouched tree (tools/CheckGuards.java, the same code the build runs).
if ! java "$here/tools/CheckGuards.java" check "$tree" "$here/upstream-guards" >&2; then
  failed+=("upstream-guards")
  [ "$keep" = true ] || exit 1
fi
while read -r line libs; do
  case "$line" in '' | '#'*) continue ;; esac
  # Second column: the libraries the file is for; none means all of them.
  if [ -n "$libs" ]; then case ",$libs," in *",$flavour,"*) ;; *) continue ;; esac; fi
  if [ -n "$before" ] && [ "$line" = "$before" ]; then echo "stopped before $line"; exit 0; fi
  count=$((count + 1))
  if (cd "$tree" && git apply --whitespace=nowarn "$here/$line") 2>/tmp/apply-err.$$; then
    echo "applied  $line"
  else
    echo "FAILED   $line" >&2
    sed 's/^/           /' /tmp/apply-err.$$ >&2
    java "$here/tools/CheckGuards.java" explain "$here/upstream-guards" "$line" | sed 's/^/           /' >&2
    failed+=("$line")
    if [ "$keep" = false ]; then rm -f /tmp/apply-err.$$; exit 1; fi
  fi
done <"$here/series"
rm -f /tmp/apply-err.$$

echo "$count patches for $flavour, ${#failed[@]} failed"
[ "${#failed[@]}" -eq 0 ] || { printf 'failed: %s\n' "${failed[@]}" >&2; exit 1; }
