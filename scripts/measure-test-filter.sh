#!/usr/bin/env bash
# The --ktest_filter that leaves the measurement tests out of a Kotlin/Native test binary run directly (test.kexe), where
# Gradle's excludeTestsMatching does not reach. The classes are listed once, in quic-quiche/measure-test-classes.txt,
# which quic-quiche/build.gradle.kts reads for the Gradle tasks.
set -euo pipefail
list="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)/quic-quiche/measure-test-classes.txt"
negative="$(grep -v '^[[:space:]]*$' "$list" | sed 's/$/.*/' | paste -sd: -)"
printf '*-%s\n' "$negative"
