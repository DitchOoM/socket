#!/usr/bin/env python3
"""The wall-clock window of a walk, for server-pull.sh to pull only the server qlogs that overlap it.

    ./qlog-window.py [--since <iso|epoch>] [--until <iso|epoch>] [<device-qlog-dir> …]

Prints `<since> <until>` as epoch seconds. A bound named on the command line is used as given; the
other comes from the device qlog directories: the first record's wall clock of the earliest file, and
the last record's wall clock (its file's reference time plus the time of its last record) of the latest.
With neither a bound nor a directory it prints nothing and exits 2: there is no window to pull by.
"""
import datetime
import os
import re
import sys

WALL = re.compile(rb'"wall_clock_time":"([^"]+)"')
LAST_TIME = re.compile(rb'"time":([0-9.]+),')


def epoch(text):
    """Seconds since the epoch from a number or an ISO-8601 instant (a trailing Z or an offset, fractions allowed)."""
    try:
        return float(text)
    except ValueError:
        pass
    text = re.sub(r"(\.\d{6})\d+", r"\1", text.replace("Z", "+00:00"))
    when = datetime.datetime.fromisoformat(text)
    return (when if when.tzinfo else when.replace(tzinfo=datetime.timezone.utc)).timestamp()


def span(path):
    """(first record's wall clock, last record's wall clock) of one qlog file, or None when it has no header."""
    with open(path, "rb") as f:
        head = f.read(8192)
        m = WALL.search(head)
        if not m:
            return None
        start = epoch(m.group(1).decode())
        f.seek(0, os.SEEK_END)
        size = f.tell()
        f.seek(max(0, size - 65536))
        times = LAST_TIME.findall(f.read())
    return start, start + (float(times[-1]) / 1000 if times else 0.0)


def window(directories):
    spans = []
    for directory in directories:
        for name in sorted(os.listdir(directory)):
            if name.endswith(".sqlog"):
                found = span(os.path.join(directory, name))
                if found:
                    spans.append(found)
    return (min(s for s, _ in spans), max(e for _, e in spans)) if spans else None


def main(argv):
    since = until = None
    directories = []
    it = iter(argv)
    for arg in it:
        if arg == "--since":
            since = epoch(next(it))
        elif arg == "--until":
            until = epoch(next(it))
        else:
            directories.append(arg)
    derived = window(directories) if directories else None
    if since is None and derived:
        since = derived[0]
    if until is None and derived:
        until = derived[1]
    if since is None or until is None:
        print("no window: name --since/--until or give device qlog directories that carry records", file=sys.stderr)
        return 2
    print(f"{since:.3f} {until:.3f}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
