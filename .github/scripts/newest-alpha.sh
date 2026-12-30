#!/usr/bin/env bash
# The newest alpha branch, by its number and not by its age: reads ref names on stdin (refs/heads/... or bare, one a line) and prints
# the integrate/5.0-alphaNN with the highest NN. alpha100 is newer than alpha99; a name with anything after the number is no alpha
# branch. Prints nothing and exits 1 when there is none, so a night without a branch is a red run and not a silent one.
set -euo pipefail
newest=$(sed -nE 's#^(refs/heads/)?(integrate/5\.0-alpha([0-9]+))$#\3 \2#p' | sort -n -k1,1 | tail -1 | cut -d' ' -f2)
if [ -z "$newest" ]; then
  echo "::error title=No alpha branch::no branch is named integrate/5.0-alphaNN" >&2
  exit 1
fi
echo "$newest"
