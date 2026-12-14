#!/usr/bin/env python3
"""Fail if a tracked file names one of the rig's real device identifiers (Android serial, iPhone UDID).

Walk and probe scripts take the device from the environment (SERIAL, DEVICE) or pick the one attached
device; a real identifier never belongs in the repo, not even as a default.

The forbidden identifiers are listed only as SHA-256 hashes of 'dev:' + the identifier in upper case, so
this file never spells them out. To forbid another device:

  printf %s "dev:$(printf %s '<id>' | tr a-z A-Z)" | shasum -a 256

  assert-no-device-id.py [--root <git-dir>] [--hashes <file>]

--hashes replaces the built-in list with one hash per line (the tests use it). A hit prints only the file
and the line, never the identifier.
"""
import argparse
import hashlib
import re
import subprocess
import sys

FORBIDDEN = {
    "5779e35b6cde3f4bb8172927e36a760290b18ff11c7f9e2127e178ae20735bd9",
    "9662da73d7a54f5c76d75812d94fa49a6de40741104aafca154e0e07ca39604d",
    "299b49b733f0cbfeb275dbe414394051a86307855c47a93b19d3693244a20f36",
}

# Runs of letters, digits and dashes. Each run is checked whole (a UDID has dashes) and piece by piece
# between dashes (a serial after ':-' in a shell default, or inside a dashed file name).
RUN = re.compile(r"[A-Za-z0-9-]+")


def digest(token):
    return hashlib.sha256(("dev:" + token.upper()).encode()).hexdigest()


def candidates(line):
    for m in RUN.finditer(line):
        run = m.group(0).strip("-")
        if len(run) >= 8:
            yield run
        if "-" in run:
            yield from (piece for piece in run.split("-") if len(piece) >= 8)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=".")
    ap.add_argument("--hashes")
    args = ap.parse_args()
    forbidden = FORBIDDEN
    if args.hashes:
        with open(args.hashes, encoding="utf-8") as f:
            forbidden = {l.strip() for l in f if l.strip()}

    files = subprocess.run(["git", "-C", args.root, "ls-files", "-z"], check=True,
                           capture_output=True).stdout.split(b"\0")
    hits = 0
    for name in filter(None, files):
        path = f"{args.root}/{name.decode()}"
        try:
            with open(path, "rb") as f:
                data = f.read()
        except (FileNotFoundError, IsADirectoryError):
            continue
        if b"\0" in data[:8192]:
            continue
        for n, line in enumerate(data.decode("latin-1").splitlines(), 1):
            if any(digest(token) in forbidden for token in candidates(line)):
                print(f"{name.decode()}:{n}: a real device identifier")
                hits += 1
    if hits:
        print(f"FAIL: {hits} line(s) name a real device. Pass it as SERIAL=/DEVICE= at run time instead.")
        return 1
    print("ok: no device identifier in tracked files")
    return 0


if __name__ == "__main__":
    sys.exit(main())
