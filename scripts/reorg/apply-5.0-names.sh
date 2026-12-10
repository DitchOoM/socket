#!/usr/bin/env bash
# The socket 5.0 rename (rename list 2026-12-09, owner decisions at its end) onto a base, in one command:
#
#   scripts/reorg/apply-5.0-names.sh <base>        e.g. integrate/5.0-alpha06
#
# Resets the current branch to <base> and makes three commits:
#   1. the rename's own scripts (this directory), so the run can be repeated;
#   2. the applied rename: packages, modules, coordinates, the checks' knowledge of them, formatted;
#   3. docs and ABI: the migration map's second hop, README/CLAUDE.md, the ABI dumps (macOS regenerated, Linux derived).
# Run it again on a newer base when other work has landed: commits 2 and 3 are replaced, nothing else is kept.
# Needs a macOS host with JDK 25 and the Android SDK (ANDROID_HOME) for step 3's dumps; elsewhere step 3 stops before them.
set -euo pipefail
base=${1:?usage: apply-5.0-names.sh <base>}
here=$(cd "$(dirname "$0")" && pwd)
top=$(git -C "$here" rev-parse --show-toplevel)
cd "$top"
[ -z "$(git status --porcelain --untracked-files=no -- . ':!scripts/reorg')" ] || { echo "working tree not clean" >&2; exit 1; }
keep=$(mktemp -d)
cp -R scripts/reorg "$keep/reorg"
git reset -q --hard "$base"
git clean -fdq -- scripts/reorg
rm -rf scripts/reorg
cp -R "$keep/reorg" scripts/reorg
rm -f scripts/reorg/packages-5.0.tsv scripts/reorg/hop2.tsv
git add scripts/reorg
git commit -qm "build(reorg): the 5.0 rename script (apply-5.0-names.sh) and its rules" -- scripts/reorg
patches=scripts/reorg/5.0-patches
tsv=$top/scripts/reorg/packages-5.0.tsv

# 2. the rename. The rows are generated from the tree, so files a newer base added are placed by the same rules.
python3 scripts/reorg/rename5.py rows
PACKAGES_TSV=$tsv python3 scripts/reorg/move-packages.py --public 5.0 > scripts/reorg/hop2.tsv
PACKAGES_TSV=$tsv python3 scripts/reorg/move-packages.py 5.0
python3 scripts/reorg/rename5.py texts
python3 scripts/reorg/rename5.py modules
# what no rule can do (the merged build script, the checks, the two imports the heuristics cannot see): patches made
# against the result of the steps above
for p in http3-merge compile-fixes checks checks-recorded lint-roots; do git apply --whitespace=nowarn "$patches/$p.patch"; done
export JAVA_HOME=${JAVA_HOME:-$(/usr/libexec/java_home -v 25 2>/dev/null || true)}
./gradlew --no-scan --offline --max-workers=4 ktlintFormat --rerun-tasks -q
git add -A -- . ':!scripts/reorg/hop2.tsv' ':!scripts/reorg/packages-5.0.tsv'
git commit -qm "refactor(5.0): the 5.0 package and module names (rename list 2026-12-09)"

# 3. docs and ABI
python3 scripts/reorg/migration-rows.py scripts/reorg/hop2.tsv
git apply --whitespace=nowarn "$patches/docs.patch" "$patches/migrate-test.patch"
if [ "$(uname)" = Darwin ]; then
  ./gradlew --no-scan --offline --max-workers=4 updateKotlinAbi -q
  python3 scripts/reorg/abi-linux.py HEAD
fi
git add -A
git commit -qm "docs(5.0): the migration map's second hop, README and CLAUDE.md module tables, ABI dumps"
