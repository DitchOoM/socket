#!/usr/bin/env bash
#
# The Android NDK and the Xcode that build published natives are named once, in native-toolchains.properties. Every CI job that installs
# cargo-ndk also installs that NDK (.github/actions/android-ndk), every build-apple job on macOS selects that Xcode (.github/actions/xcode),
# no workflow names an NDK or Xcode version of its own, and the Gradle builds read the pin instead of the newest NDK they find.
set -uo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
cd "$root"
fail=0
bad() { echo "FAIL: $1"; fail=1; }
ok() { echo "ok   $1"; }

ndk="$(sed -n 's/^androidNdk=\(.*\)$/\1/p' native-toolchains.properties)"
xc="$(sed -n 's/^xcode=\(.*\)$/\1/p' native-toolchains.properties)"
case "$ndk" in [0-9]*.[0-9]*.[0-9]*) ok "androidNdk is an exact sdkmanager revision ($ndk)" ;; *) bad "androidNdk '$ndk' is not x.y.z" ;; esac
case "$xc" in [0-9]*.[0-9]*) ok "xcode is an exact version ($xc)" ;; *) bad "xcode '$xc' is not x.y" ;; esac

# a job that installs cargo-ndk builds Android natives: it must install the pinned NDK too
for f in .github/workflows/*.yaml; do
  awk -v F="$f" '
    /^  [a-zA-Z0-9_-]+:[[:space:]]*$/ { if (job != "" && ndk && !act) print F ": job " job " installs cargo-ndk without the pinned NDK action"; job=$1; ndk=0; act=0 }
    /cargo install cargo-ndk/ { ndk=1 }
    /uses: \.\/\.github\/actions\/android-ndk/ { act=1 }
    END { if (job != "" && ndk && !act) print F ": job " job " installs cargo-ndk without the pinned NDK action" }' "$f"
done > "${TMPDIR:-/tmp}/ntc.$$"
if [ -s "${TMPDIR:-/tmp}/ntc.$$" ]; then bad "$(cat "${TMPDIR:-/tmp}/ntc.$$")"; else ok "every cargo-ndk job installs the pinned NDK"; fi
rm -f "${TMPDIR:-/tmp}/ntc.$$"

n_mac=$(grep -c "^    runs-on: macos" .github/workflows/build-apple.yaml)
n_xc=$(grep -c "uses: ./.github/actions/xcode" .github/workflows/build-apple.yaml)
[ "$n_mac" -gt 0 ] && [ "$n_mac" = "$n_xc" ] && ok "all $n_mac macOS jobs of build-apple.yaml select the pinned Xcode" || bad "build-apple.yaml has $n_mac macOS jobs and $n_xc Xcode selections"

own="$(grep -rnE "ndk;[0-9]|ndkVersion *=? *\"|Xcode_[0-9]|xcode-version|DEVELOPER_DIR=/Applications" .github --include='*.yaml' --include='*.yml' | grep -v '^\.github/actions/\(xcode\|android-ndk\)/' | grep -v '^[^:]*:[0-9]*:[[:space:]]*#' || true)"
[ -z "$own" ] && ok "no workflow names an NDK or Xcode version of its own" || bad "own version: $own"

grep -q "native-toolchains.gradle.kts" quic-quiche/build.gradle.kts && grep -q "native-toolchains.gradle.kts" udp-natives/build.gradle.kts && ok ":quic-quiche and :udp-natives read the pin" || bad "a Gradle module does not apply native-toolchains.gradle.kts"
! grep -n "maxByOrNull { it.name }" quic-quiche/build.gradle.kts udp-natives/build.gradle.kts | grep -qi ndk && ok "neither module picks the newest NDK it finds" || bad "a module still picks the newest NDK"
grep -q 'ndkVersion = androidNdkPin' quic-quiche/build.gradle.kts && grep -q 'ndkVersion = androidNdkPin' udp-natives/build.gradle.kts && ok "AGP's ndkVersion is the pin" || bad "AGP ndkVersion is not the pin"
[ "$fail" -eq 0 ] && echo "native-toolchains: ok"
exit "$fail"
