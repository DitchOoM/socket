#!/usr/bin/env bash
# Writes <outdir>/<shard>.txt for every Kotlin/Native shard of build-apple.yaml: the scheduled tasks that read a prebuilt quiche library
# (scripts/ci-before-natives.init.gradle, list mode, --dry-run: nothing runs). .github/scripts/apple-natives-check.py compares them with
# what the shard declares. Needs a Mac: the Apple targets exist only there. Usage: scripts/apple-natives-graphs.sh <outdir> [gradle args]
set -euo pipefail
out="${1:?usage: apple-natives-graphs.sh <outdir> [gradle args]}"
shift
root="$(cd "$(dirname "$0")/.." && pwd)"
mkdir -p "$out"
cd "$root"
python3 -I .github/scripts/apple-natives-check.py --plan | while IFS=$'\t' read -r slug tasks; do
  full="$out/$slug.full"
  # $tasks unquoted on purpose: a shard lists several tasks and an -x.
  # shellcheck disable=SC2086
  ./gradlew --dry-run --no-configuration-cache -Psocket.skipNativeMetadata=true \
    --init-script scripts/ci-before-natives.init.gradle -Dci.natives.list=true -Dci.natives.out="$full" "$@" $tasks >"$out/$slug.log" 2>&1 ||
    { echo "gradle failed for $slug, see $out/$slug.log" >&2; tail -20 "$out/$slug.log" >&2; exit 1; }
  grep '^needs ' "$full" >"$out/$slug.txt" || : >"$out/$slug.txt"
  echo "$slug: $(wc -l <"$out/$slug.txt" | tr -d ' ') task(s) read a prebuilt library"
done
