#!/usr/bin/env bash
#
# No tracked file holds the marks git leaves in a file it could not merge. In a source the compiler finds them; in a document, a list or a
# text that nothing compiles they would be committed and shipped.
#
#   merge-marks-guard.sh [root]
#
# The opening and the closing mark count, at the start of a line, with the space git writes behind them. The middle one alone does not: a row of
# seven equals signs underlines a heading. Exit 0: none. Exit 1: each is listed as file:line. Exit 2: not a git repository.
set -uo pipefail

root="${1:-.}"
git -C "$root" rev-parse --is-inside-work-tree >/dev/null 2>&1 || { echo "merge-marks-guard: $root is not a git work tree"; exit 2; }

found="$(git -C "$root" grep --untracked -I -n -E '^(<{7}|>{7}) ' 2>/dev/null)"
if [ -z "$found" ]; then
  echo "ok: no marks of a merge in the repository"
  exit 0
fi
cut -c1-160 <<<"$found"
echo "FAIL: a merge was committed with its marks. Keep what belongs there and delete the marks."
exit 1
