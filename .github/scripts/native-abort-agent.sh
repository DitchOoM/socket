#!/usr/bin/env bash
# Builds the CI-only native abort() reporter agent (.ci/native-abort-agent) into <out.jar>: its entry compiled for
# Java 17, so every test launcher loads it, and its reporter for Java 22, where the foreign function API is final.
# Needs a JDK 22+ javac and jar (JAVA_HOME, else PATH). A Windows test lane passes the jar as -PtestJvmAgent=<jar>.
#
# Usage: native-abort-agent.sh <out.jar>
set -euo pipefail

out="${1:?usage: $0 <out.jar>}"
here="$(cd "$(dirname "$0")/../.." && pwd)/.ci/native-abort-agent"
bin="${JAVA_HOME:+$JAVA_HOME/bin/}"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

"${bin}javac" --release 17 -d "$work/classes" "$here/src17/NativeAbortAgent.java"
"${bin}javac" --release 22 -d "$work/classes" "$here/src22/NativeAbortHandler.java"
printf 'Premain-Class: NativeAbortAgent\n' >"$work/manifest.txt"
mkdir -p "$(dirname "$out")"
"${bin}jar" --create --file "$out" --manifest "$work/manifest.txt" -C "$work/classes" .
echo "native abort() agent: $out"
