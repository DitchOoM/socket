#!/usr/bin/env bash
#
# One package is one module's. The check is the layering plugin's `checkSplitPackages` task (build-logic/conventions, covered by its
# own TestKit tests); it replaced scripts/reorg/align-modules.py --check, which was only a CI step, so a split once hid for two runs.
# This test guards the wiring, so the check cannot be dropped from the places that run it: the task is registered by the plugin and
# part of `check`, compile-everything.sh and the build-linux workflow call it, and the retired script has no --check mode again.
set -uo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
fail=0
need() { # file pattern what
  if grep -q -- "$2" "$root/$1"; then echo "ok: $3"; else echo "FAIL: $3 ($1 lacks: $2)"; fail=1; fi
}
need build-logic/conventions/src/main/kotlin/com/ditchoom/conventions/SplitPackages.kt 'register("checkSplitPackages"' "the plugin registers checkSplitPackages"
need build-logic/conventions/src/main/kotlin/com/ditchoom/conventions/SplitPackages.kt 'matching { it.name == "check" }.configureEach { dependsOn(task) }' "checkSplitPackages is part of check"
need scripts/compile-everything.sh 'checkSplitPackages' "compile-everything.sh runs it"
need .github/workflows/build-linux.yaml 'gradlew checkSplitPackages' "the build-linux workflow runs it"
if grep -q "def check" "$root/scripts/reorg/align-modules.py"; then echo "FAIL: align-modules.py has a --check mode again; the plugin's task is the one check"; fail=1; else echo "ok: align-modules.py has no --check"; fi
exit $fail
