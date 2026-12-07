#!/usr/bin/env bash
# Diff the current ABI dumps (<module>/api/{macos,linux}/..., the root module's api/...) against the alpha05
# snapshot in docs/reorg/abi-before-alpha05 (the dumps at c1ac56829, the alpha05 release commit).
#
#   scripts/reorg/abi-diff.sh                     per module: +added / -removed lines and new / deleted dump files
#   scripts/reorg/abi-diff.sh MODULE...           the same, only these modules ("." names the root module)
#   scripts/reorg/abi-diff.sh --full [MODULE...]  the unified diff itself, to compare with a step's map
#   scripts/reorg/abi-diff.sh --removals-only [MODULE...]
#                                                 exit 1 if any line was added or any dump is new ("removals only")
#
# Lines starting with `#` (the dump header) are ignored. A changed signature is one removed plus one added line.
# Both platforms are compared (macos/ and linux/); a step runs apiDump on macOS and mirrors the Linux dumps first.
# Exit: 0 clean (or, without --removals-only, always), 1 --removals-only violated, 2 usage error.
set -euo pipefail
root=$(git rev-parse --show-toplevel)
snap="$root/docs/reorg/abi-before-alpha05"
mode=stat
case "${1:-}" in
  --full) mode=full; shift ;;
  --removals-only) mode=removals; shift ;;
  -h|--help) sed -n '2,12p' "$0"; exit 0 ;;
esac
[ -d "$snap" ] || { echo "no snapshot at $snap" >&2; exit 2; }

if [ "$#" -gt 0 ]; then modules=("$@"); else
  modules=(.)
  while IFS= read -r m; do modules+=("$m"); done < <(
    { (cd "$snap" && find . -mindepth 2 -path '*/api/*' -name '*.api' | cut -d/ -f2 | grep -v '^api$' || true)
      (cd "$root" && find . -mindepth 2 -maxdepth 4 -path '*/api/*' -name '*.api' -not -path '*/build/*' | cut -d/ -f2 | grep -v '^api$' || true)
    } | sort -u)
fi

body() { grep -v '^#' "$1" 2>/dev/null || true; }   # dump without its header comments
violated=0
printf '%-26s %8s %8s  %s\n' module added removed files
for m in "${modules[@]}"; do
  if [ "$m" = . ]; then rel=api; label="(root)"; else rel="$m/api"; label=$m; fi
  files=$({ (cd "$snap" && find "$rel" -type f -name '*.api' 2>/dev/null || true)
            (cd "$root" && find "$rel" -type f -name '*.api' 2>/dev/null || true); } | sort -u)
  add=0; del=0; notes=""
  while IFS= read -r f; do
    [ -n "$f" ] || continue
    old="$snap/$f"; new="$root/$f"
    if [ ! -f "$old" ]; then notes="$notes +file:$f"; n=$(body "$new" | wc -l); add=$((add + n)); [ "$mode" = full ] && { echo "=== new dump $f"; cat "$new"; }; continue; fi
    if [ ! -f "$new" ]; then notes="$notes -file:$f"; n=$(body "$old" | wc -l); del=$((del + n)); [ "$mode" = full ] && echo "=== deleted dump $f"; continue; fi
    d=$(diff <(body "$old") <(body "$new") || true)
    a=$(printf '%s\n' "$d" | grep -c '^>' || true); r=$(printf '%s\n' "$d" | grep -c '^<' || true)
    add=$((add + a)); del=$((del + r))
    if [ "$mode" = full ] && [ -n "$d" ]; then echo "=== $f"; diff -u <(body "$old") <(body "$new") | tail -n +3 || true; fi
  done <<< "$files"
  printf '%-26s %8d %8d %s\n' "$label" "$add" "$del" "$notes"
  { [ "$add" -gt 0 ] || [[ "$notes" == *"+file:"* ]]; } && violated=1
done
if [ "$mode" = removals ] && [ "$violated" = 1 ]; then echo "removals-only violated: something was added" >&2; exit 1; fi
exit 0
