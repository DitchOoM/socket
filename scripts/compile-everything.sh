#!/usr/bin/env bash
# Compiles everything that compiles on this host, and nothing else (no tests run, nothing linked or packaged).
# Run it before merging a rename or any change to a public name: the normal gates compile only the source sets
# their own tasks need, so a benchmark, a hand-driven probe or an instrumented test can stay on old names unseen.
#
#   scripts/compile-everything.sh                 both parts
#   SKIP_PUBLISHED=1 scripts/compile-everything.sh   part 1 only (no publish, no consumer builds)
#   SKIP_ROOT=1 scripts/compile-everything.sh        part 2 only: publish to a temporary repository, then compile the consumer smoke,
#                                                    android-minsdk-consumer and footprint builds (a consumer-facing change, e.g. an
#                                                    @Experimental opt-in, is only visible here: part 1 compiles with the opt-ins the modules set)
#   LINUX_HOST=alien scripts/compile-everything.sh   adds part 3 (Linux ktlint + ABI check over ssh); skipped when unset
#
# Part 0  Always: `./gradlew checkSplitPackages` (the layering plugin's check: a package declared by two modules fails the CI build-linux job).
# Part 1  `./gradlew compileEverything` (root build.gradle.kts): every Kotlin source set of every project of this
#         build, for JVM, Android and, on macOS, macOS and iOS, and the metadata compilation of every shared source set
#         (what several targets share is type-checked once, apart from their own compilations): libraries, tests, instrumented tests, benchmarks
#         (jvm, soak, native, android-micro, android-app, baselineprofile), docs-samples, ios-probe, hprof-suspended.
# Part 2  The builds that are not part of this one and consume the PUBLISHED artifacts: .ci/consumer-smoke,
#         .ci/android-minsdk-consumer and scripts/footprint (app and kmp, probes tcp http quic h3). The host's
#         publications are put into a temporary repository first (-Dmaven.repo.local, deleted at the end), so
#         they compile against this working tree, not against what is on Maven Central.
# Part 3  Only with LINUX_HOST set: the Linux source sets' ktlint and the Linux ABI dumps, which a Mac never checks.
#         Syncs this tree to a directory of its own per run, $LINUX_HOST:git/compile-everything-linux-<commit>-<pid>-<random>
#         (so two runs, or two agents, never share one; deleted at the end, on failure too), and runs
#         `ktlintCheck checkKotlinAbi` there; LINUX_JAVA_HOME overrides the remote JDK (default: the remote's own).
#         LINUX_ANDROID_SDK sets the remote Android SDK (default: $HOME/Android/Sdk there).
# Not covered here, by design: Linux compilations (part 3 lints them, it does not compile tests), Windows, JS and wasm compilations (their lanes build them) and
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

step "part 0: repo shape (no package is declared by two modules)"
run "split packages (checkSplitPackages)" ./gradlew checkSplitPackages "${host_flags[@]}" "${flags[@]}"

step "part 1: compileEverything"
if [ "${SKIP_ROOT:-0}" = "1" ]; then echo "skipped: SKIP_ROOT=1"; else
  run "compileEverything" ./gradlew compileEverything --continue "${host_flags[@]}" "${flags[@]}"
fi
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
      step "every published AAR asks apps for the same compileSdk"
      floor=$(sed -n 's/^val minCompileSdkOfApps = \([0-9][0-9]*\).*/\1/p' build.gradle.kts)
      run "AarMetadataCheck" java scripts/AarMetadataCheck.java --repo "$repo" --expect "$floor"
      step "every published AAR with a native library keeps its native methods"
      run "AarJniRulesCheck" java scripts/AarJniRulesCheck.java --repo "$repo"
      step ".ci/android-minsdk-consumer"
      run ".ci/android-minsdk-consumer" ./gradlew -p .ci/android-minsdk-consumer compileDebugKotlin compileReleaseKotlin "${consumer[@]}"
      for probe in tcp http quic h3; do
        step "scripts/footprint/app, probe $probe"
        run "footprint/app $probe" ./gradlew -p scripts/footprint/app compileReleaseKotlin -Pscenario="$probe" -PsockV="$version" -PmavenRepoPath="$repo" --no-build-cache --no-scan --no-watch-fs
        step "scripts/footprint/kmp, probe $probe"
        run "footprint/kmp $probe" ./gradlew -p scripts/footprint/kmp ${footprint_ios:+$footprint_ios} compileKotlinJs -Pscenario="$probe" -PsockV="$version" -PmavenRepoPath="$repo" --no-build-cache --no-scan --no-watch-fs
      done
    fi
  fi
fi

step "part 3: Linux ktlint + ABI check"
if [ -z "${LINUX_HOST:-}" ]; then
  echo "skipped: set LINUX_HOST (an ssh host with a JDK) to lint the Linux source sets and check the Linux ABI dumps"
else
  remote="git/compile-everything-linux-$(git -C "$root" rev-parse --short HEAD 2>/dev/null || echo nogit)-$$-$RANDOM$RANDOM"
  ssh_opts=(-o RemoteCommand=none -o RequestTTY=no)
  if rsync -az --delete --exclude .git --exclude build --exclude .gradle --exclude '*.kexe' --exclude node_modules --exclude .kotlin --exclude local.properties \
    -e "ssh ${ssh_opts[*]}" "$root/" "$LINUX_HOST:$remote/" &&
    ssh "${ssh_opts[@]}" "$LINUX_HOST" "cd $remote && echo \"sdk.dir=${LINUX_ANDROID_SDK:-\$HOME/Android/Sdk}\" > local.properties && ${LINUX_JAVA_HOME:+JAVA_HOME=$LINUX_JAVA_HOME }./gradlew ktlintCheck checkKotlinAbi --continue -PappleTargets=false --no-daemon --console=plain --no-build-cache --no-scan --no-watch-fs --max-workers=${MAX_WORKERS:-4} -Pkotlin.incremental=false </dev/null"; then
    :
  else
    failed+=("Linux ktlint + ABI check on $LINUX_HOST")
  fi
  ssh "${ssh_opts[@]}" "$LINUX_HOST" "rm -rf $remote" || true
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
