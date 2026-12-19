#!/usr/bin/env bash
# Compiles everything that compiles on this host, and nothing else (no tests run, nothing linked or packaged).
# Run it before merging a rename or any change to a public name: the normal gates compile only the source sets
# their own tasks need, so a benchmark, a hand-driven probe or an instrumented test can stay on old names unseen.
#
#   scripts/compile-everything.sh                 both parts
#   SKIP_PUBLISHED=1 scripts/compile-everything.sh   part 1 only (no publish, no consumer builds)
#
# Part 1  `./gradlew compileEverything` (root build.gradle.kts): every Kotlin source set of every project of this
#         build, for JVM, Android and, on macOS, macOS and iOS: libraries, tests, instrumented tests, benchmarks
#         (jvm, soak, native, android-micro, android-app, baselineprofile), docs-samples, ios-probe, hprof-suspended.
# Part 2  The builds that are not part of this one and consume the PUBLISHED artifacts: .ci/consumer-smoke,
#         .ci/android-minsdk-consumer and scripts/footprint (app and kmp, probes tcp http quic h3). The host's
#         publications are put into a temporary repository first (-Dmaven.repo.local, deleted at the end), so
#         they compile against this working tree, not against what is on Maven Central.
# Not covered here, by design: Linux, Windows, JS and wasm compilations (their lanes build them) and
# .ci/validate-resolution (no Kotlin sources: it only resolves).
set -uo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root" || exit 2

if [ -z "${ANDROID_HOME:-}" ] && [ -d "$HOME/Library/Android/sdk" ]; then export ANDROID_HOME="$HOME/Library/Android/sdk"; fi
: "${ANDROID_HOME:?set ANDROID_HOME to the Android SDK}"

flags=(--no-build-cache --no-scan --no-watch-fs "--max-workers=${MAX_WORKERS:-4}" -Pkotlin.incremental=false)
case "$(uname -s)" in
  Darwin)
    host_flags=(-PlinuxTargets=false)
    host_publish=(publishMacosArm64PublicationToMavenLocal publishIosArm64PublicationToMavenLocal publishIosSimulatorArm64PublicationToMavenLocal :quic-quiche-natives:macos-arm64:publishToMavenLocal)
    consumer_native=(compileTestKotlinMacosArm64 compileTestKotlinIosSimulatorArm64)
    footprint_ios=compileKotlinIosArm64
    ;;
  *)
    host_flags=(-PappleTargets=false)
    host_publish=(publishLinuxX64PublicationToMavenLocal :quic-quiche-natives:linux-x64:publishToMavenLocal)
    consumer_native=(compileTestKotlinLinuxX64)
    footprint_ios=
    ;;
esac

failed=()
start=$(date +%s)
step() { echo; echo "==== $*"; }
run() { local name=$1; shift; if ! "$@"; then failed+=("$name"); fi; }

step "part 1: compileEverything"
run "compileEverything" ./gradlew compileEverything --continue "${host_flags[@]}" "${flags[@]}"
t1=$(date +%s)

if [ "${SKIP_PUBLISHED:-0}" != "1" ]; then
  repo=$(mktemp -d "${TMPDIR:-/tmp}/compile-everything-repo.XXXXXX")
  trap 'rm -rf "$repo"' EXIT

  step "part 2: publishing this tree's host artifacts to a temporary repository"
  if ! ./gradlew publishKotlinMultiplatformPublicationToMavenLocal publishJvmPublicationToMavenLocal publishAndroidReleasePublicationToMavenLocal \
    publishJsPublicationToMavenLocal "${host_publish[@]}" "${host_flags[@]}" "${flags[@]}" -Dmaven.repo.local="$repo" --continue; then
    failed+=("publish to the temporary repository")
  else
    # The version the build published under: the one directory of an artifact every build publishes.
    version=$(ls "$repo/com/ditchoom/tcp/" 2>/dev/null | grep -v maven-metadata | head -1)
    if [ -z "$version" ]; then
      failed+=("no version found in the temporary repository")
    else
      consumer=(-PsocketVersion="$version" -PmavenRepoPath="$repo" --no-build-cache --no-scan --no-watch-fs "--max-workers=${MAX_WORKERS:-4}")
      step ".ci/consumer-smoke ($version)"
      run ".ci/consumer-smoke" ./gradlew -p .ci/consumer-smoke compileKotlinJvm compileTestKotlinJvm "${consumer_native[@]}" "${consumer[@]}" --continue
      step ".ci/android-minsdk-consumer"
      run ".ci/android-minsdk-consumer" ./gradlew -p .ci/android-minsdk-consumer compileDebugKotlin "${consumer[@]}"
      for probe in tcp http quic h3; do
        step "scripts/footprint/app, probe $probe"
        run "footprint/app $probe" ./gradlew -p scripts/footprint/app compileReleaseKotlin -Pscenario="$probe" -PsockV="$version" -PmavenRepoPath="$repo" --no-build-cache --no-scan --no-watch-fs
        step "scripts/footprint/kmp, probe $probe"
        run "footprint/kmp $probe" ./gradlew -p scripts/footprint/kmp ${footprint_ios:+$footprint_ios} compileKotlinJs -Pscenario="$probe" -PsockV="$version" -PmavenRepoPath="$repo" --no-build-cache --no-scan --no-watch-fs
      done
    fi
  fi
fi

end=$(date +%s)
echo
echo "compile-everything: part 1 $((t1 - start))s, total $((end - start))s"
if [ ${#failed[@]} -ne 0 ]; then
  echo "compile-everything: FAILED:"
  printf '  %s\n' "${failed[@]}"
  exit 1
fi
echo "compile-everything: OK"
