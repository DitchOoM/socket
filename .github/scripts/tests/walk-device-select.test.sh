#!/usr/bin/env bash
#
# The walk scripts' phone selection: SERIAL / DEVICE wins, exactly one attached device is used, and
# none or several refuse with a list instead of guessing. adb, xcrun are stubs; the identifiers are made up.
set -euo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
mkdir "$work/bin"
fail=0
check() { if ! eval "$2"; then echo "FAIL: $1"; fail=1; fi; }

# --- Android: device-probe/common.sh ---
cat > "$work/bin/adb" <<'STUB'
#!/usr/bin/env bash
if [ "$1" = "devices" ]; then printf 'List of devices attached\n'; printf '%b' "$FAKE_ADB_ROWS"; fi
STUB
chmod +x "$work/bin/adb"
android() { # rows, [SERIAL] -> prints "<serial>" or the refusal; exit status in $?
  env -u SERIAL ${2:+SERIAL=$2} ADB="$work/bin/adb" FAKE_ADB_ROWS="$1" \
    bash -c ". '$root/quic-quiche/device-probe/common.sh' && echo \"picked=\$SERIAL\"" 2>&1
}
out="$(android 'AAAA0001\tdevice\n')"
check "one device is used" '[ "$out" = "picked=AAAA0001" ]'
out="$(android 'AAAA0001\tdevice\nBBBB0002\tdevice\n' BBBB0002)"
check "SERIAL wins with two attached" '[ "$out" = "picked=BBBB0002" ]'
rc=0; out="$(android 'AAAA0001\tdevice\nBBBB0002\tdevice\n')" || rc=$?
check "two devices without SERIAL refuse" '[ "$rc" -ne 0 ]'
check "the refusal lists both and does not pick" 'grep -q AAAA0001 <<<"$out" && grep -q BBBB0002 <<<"$out" && ! grep -q picked= <<<"$out"'
rc=0; out="$(android 'AAAA0001\tunauthorized\n')" || rc=$?
check "an unauthorized device is not selectable" '[ "$rc" -ne 0 ] && ! grep -q picked= <<<"$out"'
rc=0; out="$(android '')" || rc=$?
check "no device refuses" '[ "$rc" -ne 0 ] && grep -q "no Android device" <<<"$out"'
check "the one ready device is chosen beside an offline one" '[ "$(android "AAAA0001\\toffline\\nBBBB0002\\tdevice\\n")" = "picked=BBBB0002" ]'
check "no serial is committed in the Android scripts" '! grep -rnE "SERIAL=\"\\$\{SERIAL:-[A-Z0-9]" "$root/quic-quiche/device-probe"'

# --- iOS: ios-probe/device/common.sh ---
if command -v jq >/dev/null; then
  cat > "$work/bin/xcrun" <<'STUB'
#!/usr/bin/env bash
# xcrun devicectl list devices --json-output <file>
printf '%s' "$FAKE_DEVICES" > "${@: -1}"
STUB
  chmod +x "$work/bin/xcrun"
  dev() { printf '{"hardwareProperties":{"reality":"%s","deviceType":"%s","udid":"%s"}}' "$1" "$2" "$3"; }
  ios() { # json devices, [DEVICE]
    env -u DEVICE ${2:+DEVICE=$2} PATH="$work/bin:$PATH" FAKE_DEVICES="{\"result\":{\"devices\":[$1]}}" \
      bash -c "cd '$root/ios-probe/device' && . ./common.sh && echo \"picked=\$DEVICE\"" 2>&1
  }
  one="$(dev physical iPhone 00000000-IPHONE1)"; two="$(dev physical iPhone 00000000-IPHONE2)"; sim="$(dev simulated iPhone 00000000-SIM)"
  out="$(ios "$sim,$one")"
  check "iOS: one physical iPhone, simulators ignored" '[ "$out" = "picked=00000000-IPHONE1" ]'
  out="$(ios "$one,$two" 00000000-IPHONE2)"
  check "iOS: DEVICE wins" '[ "$out" = "picked=00000000-IPHONE2" ]'
  rc=0; out="$(ios "$one,$two")" || rc=$?
  check "iOS: two iPhones refuse and list both" '[ "$rc" -ne 0 ] && grep -q IPHONE1 <<<"$out" && grep -q IPHONE2 <<<"$out" && ! grep -q picked= <<<"$out"'
  rc=0; out="$(ios "$sim")" || rc=$?
  check "iOS: none refuses" '[ "$rc" -ne 0 ] && grep -q "no physical iPhone" <<<"$out"'
else
  echo "skip iOS selection: jq missing"
fi

# --- server-pull.sh: the untracked walk-server.env ---
rc=0; out="$(env -u SERVER_SSH WALK_SERVER_ENV="$work/absent.env" bash "$root/quic-quiche/device-probe/server-pull.sh" tag 2>&1)" || rc=$?
check "server-pull without the env file fails clearly" '[ "$rc" -ne 0 ] && grep -q "walk server not configured" <<<"$out" && grep -q "walk-server.env.example" <<<"$out"'
check "walk-server.env is untracked" 'git -C "$root" check-ignore -q quic-quiche/device-probe/walk-server.env'
check "the example holds only documentation addresses" '! grep -E "^SERVER_(HOST|SSH)=" "$root/quic-quiche/device-probe/walk-server.env.example" | grep -vE "192\.0\.2\.|198\.51\.100\.|2001:db8:|100\.(6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7])\."'
[ "$fail" -eq 0 ] && echo "walk-device-select: ok"
exit "$fail"
