#!/usr/bin/env bash
# Writes the edit you made in a quiche tree back into a patch file, keeping the file's header.
#
#   save.sh <quiche-tree> <patch-file>
#
# The tree must have been made with `apply.sh <tree> [library] --before <patch-file>`, then `git add -A && git commit -m base`
# inside it, then edited. The text of <patch-file> up to its `---` line is kept; what follows is replaced by the tree's diff
# against that commit. Header lines (`For:`, `Proof:`, ...) are yours to edit by hand.
set -euo pipefail
tree="${1:?usage: save.sh <quiche-tree> <patch-file>}"
file="${2:?usage: save.sh <quiche-tree> <patch-file>}"
[ -f "$file" ] || { echo "no such patch file: $file" >&2; exit 2; }
export GIT_CEILING_DIRECTORIES="$(dirname "$(cd "$tree" && pwd)")"
head="$(awk '{ print } /^---$/ { exit }' "$file")"
[ "$(printf '%s\n' "$head" | tail -1)" = "---" ] || { echo "$file has no --- line between its header and its diff" >&2; exit 2; }
diff="$(cd "$tree" && git add -A && git diff --cached --no-color --no-ext-diff --no-renames -U3 HEAD | grep -v '^index [0-9a-f]*\.\.[0-9a-f]*')"
[ -n "$diff" ] || { echo "the tree has no change against its last commit" >&2; exit 2; }
printf '%s\n%s\n' "$head" "$diff" > "$file"
echo "wrote $file"
