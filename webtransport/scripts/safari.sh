#!/usr/bin/env bash
# Safari for browser-interop.sh: on the Mac itself, or in an iOS simulator, whose Safari is the one an iPhone has.
#
#   WT_SAFARI=macos|ios WT_WORK=<directory> webtransport/scripts/safari.sh boot|prepare|open <url>|close|finish
#
# No driver: a page is opened as a link is, and Karma's page reports by itself (karma.config.d/opened-browser.js calls open and close). prepare
# waits for a simulator that has booted and starts the system log, close takes a screenshot before it ends Safari, finish stops the log and keeps crash reports.
# The first boot of a simulator takes minutes and keeps the machine busy after it: boot begins it and returns at once, for a job that has other work first.
# It takes over the Safari of the Mac it runs on, so it runs on a CI runner only, and not beside a Safari that is already open.
set -euo pipefail
die() { echo "::error::safari: $*" >&2; exit 1; }
[ "${GITHUB_ACTIONS:-}" = true ] || die "this opens and ends the Safari of this Mac: it runs on a CI runner only"
: "${WT_SAFARI:?macos or ios}" "${WT_WORK:?the directory for the evidence}"
case "$WT_SAFARI" in macos | ios) ;; *) die "WT_SAFARI is '$WT_SAFARI', not macos or ios" ;; esac

UDID_FILE="$WT_WORK/safari-ios.udid"
SAFARI_PID_FILE="$WT_WORK/safari-macos.pid"
HELPERS_FILE="$WT_WORK/safari-$WT_SAFARI.helpers"
STARTED="$WT_WORK/safari-$WT_SAFARI.started"
LOG="$WT_WORK/safari-$WT_SAFARI.commands.log"
WATCHED='process BEGINSWITH "com.apple.WebKit" OR process == "Safari" OR process == "MobileSafari"'

say() { echo "[safari-$WT_SAFARI] $(date -u +%H:%M:%S) $*" | tee -a "$LOG"; }
# macOS has no timeout(1): the alarm outlives the exec and ends the command.
within() { perl -e 'alarm shift; exec @ARGV or die "$ARGV[0]: $!\n"' "$@"; }
simulator() { cat "$UDID_FILE"; }
safari_on_the_mac() { pgrep -x Safari | head -1 || true; }

# The newest iPhone of this image begins to boot; its id goes to stdout. A second call finds it booted, or on its way.
begin_boot() {
  local chosen
  chosen="$(xcrun simctl list devices available -j | jq -r '
    [.devices | to_entries[] | (.key | capture("iOS-(?<major>[0-9]+)-(?<minor>[0-9]+)")) as $v
      | .value[] | select(.name | startswith("iPhone")) | {v: [($v.major | tonumber), ($v.minor | tonumber)], name, udid}]
    | sort_by([.v, (.name | test("^iPhone [0-9]+$"))]) | last | select(. != null) | "\(.udid) \(.name), iOS \(.v | map(tostring) | join("."))"')"
  [ -n "$chosen" ] || { xcrun simctl list devices >&2; die "no iPhone simulator on this machine"; }
  say "simulator: ${chosen#* }" >&2
  within 60 xcrun simctl boot "${chosen%% *}" >&2 || true # already booted is fine: bootstatus judges
  echo "${chosen%% *}"
}

prepare() {
  touch "$STARTED"
  : >"$HELPERS_FILE"
  case "$WT_SAFARI" in
    macos)
      say "macOS $(sw_vers -productVersion), Safari $(defaults read /Applications/Safari.app/Contents/Info CFBundleShortVersionString)"
      [ -z "$(safari_on_the_mac)" ] || die "a Safari is already open on this Mac"
      # A display that sleeps stops the page's timers.
      caffeinate -dimsu >/dev/null 2>&1 &
      echo $! >>"$HELPERS_FILE"
      log stream --level info --style compact --predicate "$WATCHED" >"$WT_WORK/safari-macos.system.log" 2>&1 &
      echo $! >>"$HELPERS_FILE"
      ;;
    ios)
      begin_boot >"$UDID_FILE"
      within 300 xcrun simctl bootstatus "$(simulator)" -b >>"$LOG" 2>&1 || die "the simulator did not boot within 300 s"
      say "booted"
      xcrun simctl spawn "$(simulator)" log stream --level info --style compact --predicate "$WATCHED" >"$WT_WORK/safari-ios.system.log" 2>&1 &
      echo $! >>"$HELPERS_FILE"
      ;;
  esac
}

open_page() {
  say "open $1"
  case "$WT_SAFARI" in
    macos)
      within 30 open -a Safari "$1"
      safari_on_the_mac >"$SAFARI_PID_FILE"
      ;;
    ios) within 50 xcrun simctl openurl "$(simulator)" "$1" ;;
  esac
}

# Ends the Safari that open_page noted, and no other.
end_safari_on_the_mac() {
  local pid
  pid="$(cat "$SAFARI_PID_FILE" 2>/dev/null || true)"
  [ -n "$pid" ] || { say "no Safari to end"; return; }
  : >"$SAFARI_PID_FILE"
  kill "$pid" 2>/dev/null || true
  for _ in $(seq 1 50); do
    kill -0 "$pid" 2>/dev/null || return 0
    sleep 0.2
  done
  say "Safari ($pid) did not end within 10 s"
  kill -9 "$pid" 2>/dev/null || true
}

screenshot() {
  local shot
  shot="$WT_WORK/safari-$WT_SAFARI.$(date -u +%H%M%S).png"
  case "$WT_SAFARI" in
    macos) within 15 screencapture -x "$shot" ;;
    ios) within 20 xcrun simctl io "$(simulator)" screenshot "$shot" >/dev/null 2>&1 ;;
  esac || say "no screenshot"
}

close_browser() {
  screenshot
  case "$WT_SAFARI" in
    macos) end_safari_on_the_mac ;;
    ios) within 20 xcrun simctl terminate "$(simulator)" com.apple.mobilesafari || say "no Safari to end" ;;
  esac
  say "closed"
}

finish() {
  local pid
  if [ -f "$HELPERS_FILE" ]; then
    while read -r pid; do kill "$pid" 2>/dev/null || true; done <"$HELPERS_FILE"
  fi
  # A run that was cut off never came to close.
  if [ "$WT_SAFARI" = macos ] && [ -s "$SAFARI_PID_FILE" ]; then close_browser; fi
  # A WebKit process that crashed is only told by its report; the simulator's are among the Mac's.
  if [ -f "$STARTED" ]; then
    find "$HOME/Library/Logs/DiagnosticReports" -maxdepth 1 -type f -newer "$STARTED" \( -name '*Safari*' -o -name '*WebKit*' \) \
      -exec cp {} "$WT_WORK/" \; 2>/dev/null || true
  fi
  if [ "$WT_SAFARI" = ios ] && [ -f "$UDID_FILE" ]; then
    screenshot
    within 60 xcrun simctl shutdown "$(simulator)" || true
  fi
}

case "${1:-}" in
  prepare) prepare ;;
  boot) begin_boot >/dev/null ;;
  open) open_page "${2:?a url}" ;;
  close) close_browser ;;
  finish) finish ;;
  *) die "'${1:-}' is not boot, prepare, open, close or finish" ;;
esac
