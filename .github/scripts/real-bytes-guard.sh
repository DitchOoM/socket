#!/usr/bin/env bash
#
# A recording file that holds real bytes ("socket-recording vN REAL-BYTES do not share") is never part of the repository: it
# holds the passwords and messages of whoever recorded it. Scrub it (RecordingLabel.Scrubbed) before it is committed.
#
#   real-bytes-guard.sh [root]
#
# Looks at every file git tracks or would track (new files not ignored), so a planted file turns this red before it is added.
# Only a file whose FIRST line is the label counts: a document that quotes the label does not.
# Exit 0: none. Exit 1: the files are listed, one per line, with how to fix it. Exit 2: not a git repository.
set -uo pipefail

root="${1:-.}"
git -C "$root" rev-parse --is-inside-work-tree >/dev/null 2>&1 || { echo "real-bytes-guard: $root is not a git work tree"; exit 2; }

# Cheap pass: git looks for the label at the start of any line, binary files included. Exact pass: it must be line one.
candidates="$(git -C "$root" grep --untracked -a -l -E '^socket-recording v[0-9]+ REAL-BYTES' 2>/dev/null)"
found=()
while IFS= read -r name; do
  [ -n "$name" ] || continue
  first="$(head -n 1 "$root/$name" 2>/dev/null | head -c 120 | tr -d '\000')"
  if [[ "$first" =~ ^socket-recording\ v[0-9]+\ REAL-BYTES ]]; then found+=("$name"); fi
done <<<"$candidates"

if [ "${#found[@]}" -eq 0 ]; then
  echo "ok: no REAL-BYTES recording in the repository"
  exit 0
fi
for name in "${found[@]}"; do echo "$name: a recording of real bytes"; done
echo "FAIL: ${#found[@]} recording(s) of real bytes. Scrub it (the Scrubbed label) or delete it; real bytes are never committed."
exit 1
