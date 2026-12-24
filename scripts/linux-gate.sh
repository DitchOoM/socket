#!/usr/bin/env bash
# Pre-push Linux gate: runs the Kotlin/Native Linux test binaries (test.kexe) in a pinned container, so the result
# does not depend on the host's trust store, libraries or leftovers. A macOS host cannot compile any Linux target,
# so this runs on a Linux box (x86_64 for linuxX64) and, for linuxArm64, on any arm64 host that can run containers.
#
# Modes
#   scripts/linux-gate.sh                    on a Linux host with docker or podman, from a repo checkout:
#                                            generate the harness certs, link linuxX64 test binaries with Gradle ON
#                                            THE HOST, bring the compose harness up, run every module's test.kexe in
#                                            the container, tear the harness down, print PASSED/FAILED per module.
#   scripts/linux-gate.sh --stage-arm64 DIR  on a Linux host: cross-link linuxArm64 test binaries and copy them,
#                                            each module's testcerts/ and the harness ca.crt into DIR (to carry to an
#                                            arm64 Mac). Runs nothing.
#   scripts/linux-gate.sh --run-staged DIR   on any host (needs only this script, test-harness/linux-gate/Containerfile
#                                            and a container engine): build the image for the host architecture and
#                                            run the staged binaries. No Gradle, no harness.
#
# Apple `container` on an arm64 Mac (the linuxArm64 one-liner; the engine is auto-detected, or pass --engine):
#   alien$ scripts/linux-gate.sh --stage-arm64 /tmp/arm64-stage        # then copy /tmp/arm64-stage to the Mac
#   mac$   scripts/linux-gate.sh --run-staged /path/to/arm64-stage
#
# Options
#   --engine docker|podman|container   container runtime (default: first of docker, podman, container found)
#   --modules a,b,c                    only these module dirs ("." is the root project); default: all with a binary
#   --filter PATTERN                   passed to each binary as --ktest_filter=PATTERN
#   --no-harness                       do not manage the compose harness (tests that need it skip themselves)
#   --no-link                          do not run Gradle; use the binaries already built
#   --log-dir DIR                      per-module logs (default: build/linux-gate)
#   --timeout SECONDS                  per-module cap (default 1800)
#
# What the container needs from the host, and why
#   * Default mode runs with --network host. The harness (docker compose) publishes its servers on the HOST's
#     127.0.0.1 (echo 14000, tls 14443..14503 (14503 is the SNI-strict vhost: only `localhost` is served), toxiproxy 8474, udp-echo, quic-echo, controller ...) and the blackhole
#     endpoint lives on the compose bridge at 172.30.0.99; neither is reachable from a bridged container. The
#     host's own trust store is still untouched: the CA lives only in the image.
#   * Outbound network is needed by the tests that talk to PUBLIC endpoints (they skip themselves when unreachable):
#     the http3/webtransport/quic public-interop suites (e.g. webtransport.day) and any real-DNS/real-host TLS
#     tests. Everything harness-backed (the 10 TLS conformance tests among them) is host-local.
#   * --security-opt seccomp=unconfined on docker/podman: Docker's default profile blocks io_uring, which the
#     linuxX64 transport uses; this is a test rig, not a sandbox. The user is mapped to the caller's uid so files
#     a test writes into the checkout are not root-owned.
#   * The image is tagged socket-linux-gate:<arch>-<first 12 hex of sha256(ca.crt)>. It is built once per CA and
#     the layers (pinned Ubuntu, packages) are cached; see test-harness/linux-gate/Containerfile.
#
# JVM tests are not run here (the image has no JDK): this gate covers what only Linux can compile and run.
# Exit status: 0 only if every module passed and at least one ran.
set -euo pipefail

usage() { sed -n '2,/^set -euo/p' "$0" | sed '$d' | sed 's/^# \{0,1\}//'; }

mode=run
stage_dir=""
engine=""
modules=""
ktest_filter=""
manage_harness=1
do_link=1
timeout_s=1800
log_dir=""

while [ $# -gt 0 ]; do
    case "$1" in
        --stage-arm64) mode=stage; stage_dir="${2:?--stage-arm64 needs DIR}"; shift 2 ;;
        --run-staged) mode=staged; stage_dir="${2:?--run-staged needs DIR}"; shift 2 ;;
        --engine) engine="${2:?}"; shift 2 ;;
        --modules) modules="${2:?}"; shift 2 ;;
        --filter) ktest_filter="${2:?}"; shift 2 ;;
        --no-harness) manage_harness=0; shift ;;
        --no-link) do_link=0; shift ;;
        --log-dir) log_dir="${2:?}"; shift 2 ;;
        --timeout) timeout_s="${2:?}"; shift 2 ;;
        -h | --help) usage; exit 0 ;;
        *) echo "unknown argument: $1" >&2; usage >&2; exit 2 ;;
    esac
done

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="$(cd "$script_dir/.." && pwd)"
containerfile="$repo/test-harness/linux-gate/Containerfile"
[ -f "$containerfile" ] || { echo "missing $containerfile" >&2; exit 2; }
log_dir="${log_dir:-$repo/build/linux-gate}"
mkdir -p "$log_dir"

if [ -z "$engine" ]; then
    for e in docker podman container; do
        if command -v "$e" >/dev/null 2>&1; then engine="$e"; break; fi
    done
fi
[ -n "$engine" ] || { echo "no container engine (docker, podman, container) on PATH" >&2; exit 2; }

if command -v timeout >/dev/null 2>&1; then
    tmo=(timeout "$timeout_s")
elif command -v gtimeout >/dev/null 2>&1; then
    tmo=(gtimeout "$timeout_s")
else
    tmo=()
fi

host_arch="$(uname -m)"
case "$host_arch" in
    x86_64 | amd64) host_arch=x64 ;;
    aarch64 | arm64) host_arch=arm64 ;;
esac

gradle() {
    if [ -z "${ANDROID_HOME:-}" ] && [ -d "$HOME/Android/Sdk" ]; then export ANDROID_HOME="$HOME/Android/Sdk"; fi
    (cd "$repo" && ./gradlew --console=plain --continue "$@")
}

# --- stage mode: link arm64 on this (x86_64 Linux) host and copy what the Mac needs ----------------------------------
find_binaries() { # $1 = linuxX64|linuxArm64 ; prints module dirs ("." = root) that hold a test.kexe
    local suffix="build/bin/$1/debugTest/test.kexe" f
    while IFS= read -r f; do
        f="${f#./}"
        if [ "$f" = "$suffix" ]; then echo "."; else echo "${f%/"$suffix"}"; fi
    done < <(cd "$repo" && find . -path "*/$suffix" -not -path "./.*/*" | sort)
}

if [ "$mode" = stage ]; then
    [ "$do_link" = 1 ] && gradle linkDebugTestLinuxArm64
    bash "$repo/test-harness/tls/gen-certs.sh" >/dev/null
    mkdir -p "$stage_dir"
    count=0
    while IFS= read -r m; do
        if [ -n "$modules" ] && ! [[ ",$modules," == *",$m,"* ]]; then continue; fi
        dest="$stage_dir/$m"
        [ "$m" = "." ] && dest="$stage_dir/root"
        mkdir -p "$dest"
        cp "$repo/$m/build/bin/linuxArm64/debugTest/test.kexe" "$dest/test.kexe"
        if [ -d "$repo/$m/testcerts" ]; then rm -rf "$dest/testcerts"; cp -R "$repo/$m/testcerts" "$dest/testcerts"; fi
        count=$((count + 1))
    done < <(find_binaries linuxArm64)
    cp "$repo/test-harness/tls/certs/ca.crt" "$stage_dir/ca.crt"
    echo "staged $count linuxArm64 test binaries into $stage_dir"
    exit 0
fi

# --- image ------------------------------------------------------------------------------------------------------------
if [ "$mode" = staged ]; then
    ca="$stage_dir/ca.crt"
else
    bash "$repo/test-harness/tls/gen-certs.sh" >/dev/null
    ca="$repo/test-harness/tls/certs/ca.crt"
fi
[ -f "$ca" ] || { echo "missing harness CA $ca" >&2; exit 2; }
if command -v sha256sum >/dev/null 2>&1; then ca_hash="$(sha256sum "$ca" | cut -c1-12)"; else ca_hash="$(shasum -a 256 "$ca" | cut -c1-12)"; fi
image="socket-linux-gate:$host_arch-$ca_hash"

if "$engine" image inspect "$image" >/dev/null 2>&1; then
    echo "image $image: cached"
else
    ctx="$(mktemp -d)"
    trap 'rm -rf "$ctx"' EXIT
    cp "$containerfile" "$ctx/Containerfile"
    cp "$ca" "$ctx/ca.crt"
    echo "image $image: building with $engine"
    "$engine" build -f "$ctx/Containerfile" -t "$image" "$ctx" >"$log_dir/image-build.log" 2>&1 \
        || { tail -30 "$log_dir/image-build.log" >&2; echo "image build failed (full log $log_dir/image-build.log)" >&2; exit 2; }
fi

# --- link + harness (default mode only) -------------------------------------------------------------------------------
harness_started=0
cleanup() {
    if [ "$harness_started" = 1 ]; then gradle harnessDown >"$log_dir/harness-down.log" 2>&1 || true; fi
    [ -n "${ctx:-}" ] && rm -rf "$ctx"
    return 0
}
trap cleanup EXIT

if [ "$mode" = run ]; then
    [ "$do_link" = 1 ] && gradle linkDebugTestLinuxX64
    if [ "$manage_harness" = 1 ]; then
        if (exec 3<>/dev/tcp/127.0.0.1/14000) 2>/dev/null; then
            echo "harness: already up on 127.0.0.1:14000, leaving it as found"
        else
            echo "harness: starting (gradle harnessUp)"
            gradle harnessUp >"$log_dir/harness-up.log" 2>&1 || { tail -20 "$log_dir/harness-up.log" >&2; echo "harness failed to start" >&2; exit 2; }
            harness_started=1
        fi
    fi
fi

# --- run --------------------------------------------------------------------------------------------------------------
run_flags=(run --rm)
case "$engine" in
    docker | podman)
        run_flags+=(--security-opt seccomp=unconfined --user "$(id -u):$(id -g)" -e HOME=/tmp)
        [ "$mode" = run ] && run_flags+=(--network host)
        ;;
esac

if [ "$mode" = run ]; then
    mods=()
    while IFS= read -r m; do mods+=("$m"); done < <(find_binaries linuxX64)
else
    mods=()
    for d in "$stage_dir"/*/; do
        [ -f "${d}test.kexe" ] && mods+=("$(basename "$d")")
    done
fi

failed=0
ran=0
summary=()
for m in ${mods[@]+"${mods[@]}"}; do
    if [ -n "$modules" ] && ! [[ ",$modules," == *",$m,"* ]]; then continue; fi
    name="$m"; [ "$m" = "." ] && name=root
    log="$log_dir/$name.log"
    if [ "$mode" = run ]; then
        workdir="/repo/$m"; [ "$m" = "." ] && workdir=/repo
        bin="./build/bin/linuxX64/debugTest/test.kexe"
        mount=(-v "$repo:/repo")
    else
        workdir=/work
        bin="./test.kexe"
        mount=(-v "$stage_dir/$m:/work")
    fi
    args=()
    # Not the measurement tests unless a filter was asked for: they print tables and assert nothing (quic-quiche/build.gradle.kts).
    args+=("--ktest_filter=${ktest_filter:-$("$script_dir/measure-test-filter.sh")}")
    printf '%-18s ' "$name"
    start=$SECONDS
    rc=0
    ${tmo[@]+"${tmo[@]}"} "$engine" "${run_flags[@]}" "${mount[@]}" -w "$workdir" "$image" "$bin" ${args[@]+"${args[@]}"} >"$log" 2>&1 || rc=$?
    passed="$(sed -n 's/.*\[ *PASSED *\] *\([0-9]*\) test.*/\1/p' "$log" | tail -1)"
    nfail="$(sed -n 's/.*\[ *FAILED *\] *\([0-9]*\) test.*/\1/p' "$log" | tail -1)"
    if [ "$rc" = 0 ]; then
        line="PASSED ${passed:-?} tests"
    else
        line="FAILED rc=$rc passed=${passed:-0} failed=${nfail:-?}  (log $log)"
        failed=$((failed + 1))
    fi
    ran=$((ran + 1))
    echo "$line  ($((SECONDS - start))s)"
    summary+=("$name: $line")
done

echo
echo "linux-gate ($image, engine $engine, mode $mode): $ran modules, $failed failed"
[ "$ran" -gt 0 ] || { echo "no test binaries found" >&2; exit 1; }
[ "$failed" = 0 ]
