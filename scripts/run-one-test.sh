#!/usr/bin/env bash
# Runs ONE test class of a module's jvmTest in a plain JVM, in seconds, with the module's own class path, JVM arguments and
# service-loaded listeners (leak kit, pool-out): `scripts/run-one-test.sh :quic-quiche com.ditchoom.quic.quiche.core.conn.RebindLadderTests`
# Needs the module's test classes built (`./gradlew -PleakKit :quic-quiche:jvmTestClasses`); add -Dleakkit.guard.seconds=5 style options after the class.
# Why not `--tests`: in :quic-quiche it did not restrict the run (the whole module started); the cause is not found yet, this is the way round it.
set -euo pipefail
module=${1:?module, for example :quic-quiche}
class=${2:?test class, fully qualified}
shift 2
root=$(cd "$(dirname "$0")/.." && pwd)
out=$(mktemp -d)
"$root/gradlew" --no-watch-fs -q -PleakKit -I "$root/scripts/run-one-test.init.gradle.kts" -PlaunchModule="$module" -PlaunchOut="$out" "$module:printJvmTestLaunch"
cd "$(cat "$out/workdir.txt")"
mkdir -p build/jvm-logs
exec java "@$out/jvm-args.txt" "$@" -cp "$(cat "$out/classpath.txt")" "$root/scripts/RunOneTestClass.java" "$class"
