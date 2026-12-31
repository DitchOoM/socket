#!/usr/bin/env bash
# close-after-ack.py on net logs of three sessions: in order it passes; a close before the acknowledgement, before the last bytes, or a missing
# session is red. The log's last line is cut, as in the log of a Chrome that was ended.
set -euo pipefail
cd "$(dirname "$0")/../../.."
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
log() { # <sessions> <order of the last one: letters of d(ata) e(nd of the data) a(ck) c(lose) s(kipped number) l(ost packet)>
  python3 -I - "$@" <<'PY'
import json, sys
names = ["QUIC_SESSION_WEBTRANSPORT_CLIENT_ALIVE", "QUIC_SESSION_UNAUTHENTICATED_PACKET_HEADER_RECEIVED", "QUIC_SESSION_STREAM_FRAME_RECEIVED", "QUIC_SESSION_ACK_FRAME_SENT"]
print(json.dumps({"constants": {"logEventTypes": {n: i for i, n in enumerate(names)}}})[:-1] + ",")
print('"events": [')
def say(source, kind, params): print(json.dumps({"source": {"id": source}, "type": kind, "params": params}) + ",")
count = int(sys.argv[1])
for s in range(count):
    say(s, 0, {"url": f"https://127.0.0.1:1/giveandclose/{s}"})
    packet, missing = 0, []
    for step in (sys.argv[2] if s == count - 1 else "deac"):
        if step == "a":
            say(s, 3, {"largest_observed": packet, "missing_packets": missing}); continue
        packet += 1
        if step in "sl":
            missing = missing + [packet]; continue
        say(s, 1, {"packet_number": packet})
        frame = {"d": (7, 0, 10, False), "e": (7, 10, 5, True), "c": (0, 5, 9, True)}[step]
        say(s, 2, dict(zip(("stream_id", "offset", "length", "fin"), frame)))
print('{"source": {"id": 0}, "ty', end="")
PY
}
fail=0
expect() { # <what> <exit status> <sessions> <order>
  log "$3" "$4" > "$tmp/log"
  got=0; python3 -I webtransport/scripts/close-after-ack.py "$tmp/log" > "$tmp/out" 2>&1 || got=$?
  if [ "$got" = "$2" ]; then echo "ok: $1"; else echo "FAIL: $1 (exit $got)"; cat "$tmp/out"; fail=1; fi
}
expect "data, end, acknowledgement, close" 0 3 deac
expect "the close before the acknowledgement" 1 3 deca
expect "the close before the last bytes" 1 3 dcea
expect "an acknowledgement of the first bytes only" 1 3 daec
expect "a skipped number, which every acknowledgement lists as missing" 0 3 dseac
expect "a lost packet whose bytes came again" 0 3 ledac
expect "a lost packet whose bytes came again, and nobody acknowledged them" 1 3 leadc
expect "no close in the log" 1 3 dea
expect "a session is missing" 1 2 deac
exit "$fail"
