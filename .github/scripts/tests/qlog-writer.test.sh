#!/usr/bin/env bash
# The qlog writer's own tests run with the script tests, so a change of patch 0084 that breaks its ring, its file or its count of lost
# records fails in seconds, before any native build.
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
out="$("$root/scripts/qlog-writer-test.sh" 2>&1)" || { echo "$out"; echo "FAIL qlog-writer"; exit 1; }
echo "$out" | grep -q "a_loss_is_in_the_file_though_the_ring_was_full_at_the_end ... ok" || { echo "$out"; echo "FAIL: the loss test did not run"; exit 1; }
echo "PASS qlog-writer"
