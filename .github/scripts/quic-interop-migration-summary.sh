#!/usr/bin/env bash
# The first MIGRATION-SUMMARY line our client printed in a migrating cell's logs, written to <out> (an empty file when the
# client printed none: the judge reads that as "the client did not finish the transfer"). The one place that knows how the
# summary is found, shared by quic-interop-gate.yaml's Run step and the local gate's scripts/local-gate/remote/interop-cells.sh,
# so the two cannot drift. Usage: quic-interop-migration-summary.sh <logs-dir> <out-file>
set -uo pipefail
logs=${1:?usage: quic-interop-migration-summary.sh <logs-dir> <out-file>}
out=${2:?usage: quic-interop-migration-summary.sh <logs-dir> <out-file>}
find "$logs" -name output.txt -exec grep -h -o 'MIGRATION-SUMMARY.*' {} + 2>/dev/null | head -1 > "$out" || true
exit 0
