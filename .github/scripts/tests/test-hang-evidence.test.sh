#!/usr/bin/env bash
# test-hang-evidence.sh on a JVM whose heap is nearly full and whose exit never ends: the threads, histogram, recording and
# heap are kept, and the JVM is gone.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
dir=$(mktemp -d)
trap 'kill -KILL "${jvm:-}" 2>/dev/null || true; rm -rf "$dir"' EXIT
cat > "$dir/HangEvidenceProbe.java" <<'J'
import java.util.ArrayList;
import java.util.List;
public class HangEvidenceProbe {
    static final List<byte[]> KEEP = new ArrayList<>();
    public static void main(String[] args) throws Exception {
        for (int i = 0; i < 112 * 64; i++) KEEP.add(new byte[1 << 14]);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { try { Thread.sleep(600_000); } catch (InterruptedException e) { } }));
        System.out.println("full");
        Thread.sleep(600_000);
    }
}
J
javac -d "$dir" "$dir/HangEvidenceProbe.java"
java -Xmx128m -XX:+UseG1GC -XX:StartFlightRecording=settings=default -cp "$dir" HangEvidenceProbe "$dir" > "$dir/out.txt" 2>&1 &
jvm=$!
disown "$jvm"
for _ in $(seq 1 300); do grep -q '^full$' "$dir/out.txt" && break; sleep 0.1; done
grep -q '^full$' "$dir/out.txt" || { echo "FAIL: the probe did not start"; cat "$dir/out.txt"; exit 1; }
EVIDENCE_PATTERN="HangEvidenceProbe $dir" EVIDENCE_GRACE=2 bash "$here/../test-hang-evidence.sh" 0 "$dir/o" > "$dir/log.txt" 2>&1
for f in threads-$jvm.txt histogram-$jvm.txt jfr-hang-$jvm.jfr heap-$jvm.hprof.gz; do
  [ -s "$dir/o/$f" ] || { echo "FAIL: $f is missing or empty"; cat "$dir/log.txt"; exit 1; }
done
gone() { case "$(ps -o stat= -p "$jvm" 2>/dev/null || true)" in "" | Z*) return 0 ;; *) return 1 ;; esac; }
for _ in $(seq 1 100); do gone && break; sleep 0.1; done # a killed process takes a moment to leave
gone || { echo "FAIL: the JVM is still running"; exit 1; }
echo "PASS: threads, histogram, recording and heap kept, and the JVM is gone"
