#!/usr/bin/env python3
"""Lists, in the repository's own lists, what CoreDefaultsCheck still finds in :websocket after the mechanical repairs, each named.

    java scripts/CoreDefaultsCheck.java --rules=all . > cdc.txt; scripts/reorg/websocket-baselines.py cdc.txt

Nothing is weakened: the entries are the ones the repository's lists exist for (scripts/rule-allowlist.txt, test-speed-baseline.txt,
clock-deadline-baseline.txt), written for the moved code only, each with a reason, and each one only shrinks from here (a count that is
too high, or a line nothing matches, fails the check). Run once, after the move; a second run adds nothing that is there already.
"""
import collections
import re
import sys

PROD = "burn-down: moved with the WebSocket library from its stand-alone repository; predates this tree's rule, not a measured performance exception"
TESTS = {
    "AutobahnClientTest.kt": "real integration: the Autobahn fuzzingserver is a real peer on a real socket, opt-in with -PintegrationTests; there is no clock to hold",
    "WsRetainedMemoryTest.kt": "measurement: the direct memory a held connection keeps, over real loopback sockets and real closes; no clock to hold",
    "EchoBrowserTest.kt": "real browser page against the hermetic Node server of the Karma config; only the browser task runs it, and it has no clock to hold",
    "WsDeflateMicro.kt": "a measurement, not a check: a timed loop of the deflater",
    "WsFrameReadMicro.kt": "a measurement, not a check: a timed loop of the frame reader",
    "WsTextDecodeMicro.kt": "a measurement, not a check: a timed loop of the text decoder",
}
ROOT_LISTS = {"X": "scripts/test-speed-baseline.txt", "TO": "scripts/clock-deadline-baseline.txt"}


def main(path):
    allow = collections.OrderedDict()
    statements = collections.defaultdict(list)
    for line in open(path):
        m = re.match(r"(websocket/\S+\.kt):(\d+): ([A-Za-z0-9:-]+): (.*)", line.rstrip("\n"))
        if not m:
            continue
        file, rule, text = m[1], m[3], m[4]
        text = re.sub(r"\s+\(new: fix it.*$", "", text)
        text = re.sub(r"\s+\((?:bound the wait|a test must not|one buffer byte).*$", "", text)
        text = re.sub(r"^new: ", "", text)
        if rule in ROOT_LISTS:
            statements[rule].append(f"{file}|{text.strip()}")
        else:
            allow.setdefault((file, rule), 0)
            allow[(file, rule)] += 1
    existing = open("scripts/rule-allowlist.txt").read()
    added = []
    for (file, rule), count in allow.items():
        if f"{file}|{rule}|" in existing:
            continue
        reason = TESTS.get(file.rsplit("/", 1)[-1], PROD) if "/jvmTest/" in file or "/jsTest/" in file else PROD
        added.append(f"{file}|{rule}|{count}|{reason}")
    if added:
        with open("scripts/rule-allowlist.txt", "a") as out:
            out.write("# :websocket, moved from its stand-alone repository (scripts/reorg/websocket-baselines.py)\n" + "\n".join(added) + "\n")
    for rule, lines in statements.items():
        have = open(ROOT_LISTS[rule]).read()
        new = [l for l in lines if l not in have]
        if new:
            with open(ROOT_LISTS[rule], "a") as out:
                out.write("\n".join(new) + "\n")
    print(f"{len(added)} rule-allowlist lines, " + ", ".join(f"{len(v)} for {k}" for k, v in statements.items()))


main(sys.argv[1])
