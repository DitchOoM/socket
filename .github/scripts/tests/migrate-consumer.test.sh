#!/usr/bin/env bash
# scripts/reorg/migrate-consumer.py: a consumer's old socket names become the 5.0 ones, and what the map cannot
# decide is reported, not guessed.
set -euo pipefail
root=$(cd "$(dirname "$0")/../../.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
fails=0
expect() { if grep -qF -- "$3" <<<"$2"; then echo "ok: $1"; else echo "FAIL: $1: no '$3' in:"; echo "$2"; fails=$((fails + 1)); fi; }

mkdir -p "$tmp/app/src" "$tmp/app/build" "$tmp/plain"
cat > "$tmp/app/src/A.kt" <<'K'
package app

import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.NetworkMonitor
import com.ditchoom.socket.open
import com.ditchoom.socket.quic.FlowControl as Window
import com.ditchoom.socket.quic.*
import com.ditchoom.socket.quic.QuicheApi
import com.ditchoom.socket.transport.NetworkId.Link
import com.ditchoom.socket.sansio.transport
import com.ditchoom.socket.transport.TcpTransport
import com.ditchoom.socket.transport.FallbackTransport
import com.ditchoom.sansio.End

val x: com.ditchoom.socket.testkit.trace.TraceSink = TODO()
val notOurs = com.ditchoom.socket.NetworkMonitorOfMine
K
printf 'implementation("com.ditchoom:socket-quic-default:5.0.0")\nimplementation("com.ditchoom:socket-quic-default-mine:1")\n' > "$tmp/app/build.gradle.kts"
printf -- '-keep class com.ditchoom.socket.NetworkMonitorInitializer\n' > "$tmp/app/rules.pro"
cp "$tmp/app/src/A.kt" "$tmp/app/build/A.kt"
cp -R "$tmp/app/src" "$tmp/before"

out=$(python3 "$root/scripts/reorg/migrate-consumer.py" --dry-run "$tmp/app") && status=0 || status=$?
[ "$status" = 1 ] || { echo "FAIL: work left by hand exits 1, not $status"; fails=$((fails + 1)); }
diff -r "$tmp/before" "$tmp/app/src" >/dev/null || { echo "FAIL: --dry-run wrote"; fails=$((fails + 1)); }

out=$(python3 "$root/scripts/reorg/migrate-consumer.py" "$tmp/app") || true
kt=$(cat "$tmp/app/src/A.kt")
expect "a type's import" "$kt" "import com.ditchoom.network.NetworkMonitor"
expect "an extension's import" "$kt" "import com.ditchoom.network.open"
expect "an alias stays" "$kt" "import com.ditchoom.socket.quic.tuning.FlowControl as Window"
expect "a nested name" "$kt" "import com.ditchoom.network.NetworkId.Link"
expect "an alpha05 sans-io end moved to outcome" "$kt" "import com.ditchoom.outcome.End"
expect "transport()" "$kt" "import com.ditchoom.socket.transport"
expect "a qualified name in code" "$kt" "val x: com.ditchoom.socket.trace.TraceSink"
expect "what did not move stays" "$kt" "import com.ditchoom.socket.ClientSocket"
expect "a longer name is another name" "$kt" "com.ditchoom.socket.NetworkMonitorOfMine"
expect "a coordinate" "$(cat "$tmp/app/build.gradle.kts")" '"com.ditchoom:socket-quic:5.0.0"'
expect "a longer coordinate is another one" "$(cat "$tmp/app/build.gradle.kts")" '"com.ditchoom:socket-quic-default-mine:1"'
expect "a ProGuard rule" "$(cat "$tmp/app/rules.pro")" "com.ditchoom.network.NetworkMonitorInitializer"
expect "a 4.x transport names its replacement" "$out" "by hand: com.ditchoom.socket.transport.TcpTransport: use com.ditchoom.socket.ClientSocket.connect (connectTls for TLS)"
expect "a deleted 4.x transport is reported" "$out" "by hand: com.ditchoom.socket.transport.FallbackTransport: no longer public"
expect "a name with no replacement is reported" "$out" "A.kt:8: by hand: com.ditchoom.socket.quic.QuicheApi: no longer public"
expect "a wildcard import is reported" "$out" "A.kt:7: by hand: com.ditchoom.socket.quic.*:"
cmp -s "$tmp/app/build/A.kt" "$tmp/before/A.kt" && echo "ok: build/ is left alone" || { echo "FAIL: build/ was rewritten"; fails=$((fails + 1)); }

again=$(python3 "$root/scripts/reorg/migrate-consumer.py" "$tmp/app") || true
expect "a second run changes nothing" "$again" "0 lines changed"
echo 'import com.ditchoom.socket.ClientSocket' > "$tmp/plain/B.kt"
python3 "$root/scripts/reorg/migrate-consumer.py" "$tmp/plain" >/dev/null && echo "ok: nothing to do exits 0" || { echo "FAIL: nothing to do must exit 0"; fails=$((fails + 1)); }

[ "$fails" = 0 ] || { echo "$fails failed"; exit 1; }
