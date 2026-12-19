#!/usr/bin/env bash
#
# One package is one module's: align-modules.py --check lists every main package two modules declare. It was only a CI step
# (build-linux, run 50488734084 on), so a split hid for two runs behind CoreDefaultsCheck's own exemption; every local gate
# that runs this directory now runs it too.
set -uo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
if out=$(python3 "$root/scripts/reorg/align-modules.py" --check); then echo "ok: no package is declared by two modules"; else echo "FAIL: $out"; exit 1; fi
