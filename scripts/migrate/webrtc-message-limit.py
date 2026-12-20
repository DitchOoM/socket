#!/usr/bin/env python3
"""Moves a webrtc checkout from its own ReceiveMessageLimit onto socket io's com.ditchoom.io.message.MessageLimit (DS15, step A8).

Run it in webrtc's own port branch once webrtc builds against socket 5 (R4/Z3): the new type is not on socket 4.5.0, so the result does
not compile before that. No typealias is left behind. Dry run by default; --apply writes.

  scripts/migrate/webrtc-message-limit.py <webrtc checkout> [--apply]

Mechanical (done here): the type is renamed ReceiveMessageLimit -> MessageLimit in every .kt file, its imports point at
com.ditchoom.io.message.MessageLimit (added where the user sat in the same package), and the old definition is deleted.

Not mechanical (listed, done by hand; each is a row in docs/design/message-types-conformance.md):
  - `ReceiveMessageLimit.Bytes(n)`: io's Bytes holds a ByteCount and has a private constructor; the construction is
    `MessageLimit.of(n.bytes)`, which answers `Made` (a Limit or NotPositive), so the call site says what a zero means.
  - `limit.value`: io's field is `size` (a ByteCount): `.size.inWholeBytes`.
  - `require(...)` in Bytes' init is gone with the constructor: no generic exception.
"""
import pathlib
import re
import sys

OLD = "ReceiveMessageLimit"
NEW = "MessageLimit"
OLD_IMPORT = "import com.ditchoom.webrtc.sctp.association.ReceiveMessageLimit"
NEW_IMPORT = "import com.ditchoom.io.message.MessageLimit"
DEFINITION = "webrtc-sctp/src/commonMain/kotlin/com/ditchoom/webrtc/sctp/association/ReceiveMessageLimit.kt"
HAND = [
    (re.compile(r"MessageLimit\.Bytes\("), "construction: use MessageLimit.of(n.bytes) and handle Made"),
    (re.compile(r"MessageLimit\.Bytes\b.*\.value\b|\.value\b.*MessageLimit\.Bytes\b"), "field: .value is .size.inWholeBytes"),
]


def main() -> int:
    if len(sys.argv) < 2:
        print(__doc__)
        return 2
    root = pathlib.Path(sys.argv[1])
    apply = "--apply" in sys.argv
    changed, hand = 0, []
    for path in sorted(root.rglob("*.kt")):
        rel = path.relative_to(root).as_posix()
        if "/build/" in rel or rel == DEFINITION:
            continue
        text = path.read_text()
        if OLD not in text:
            continue
        out = text.replace(OLD_IMPORT, NEW_IMPORT)
        out = re.sub(r"\b%s\b" % OLD, NEW, out)
        if NEW_IMPORT not in out and re.search(r"^package com\.ditchoom\.webrtc\.sctp\.association\s*$", out, re.M):
            out = re.sub(r"(^package [^\n]+\n)", r"\1\n" + NEW_IMPORT + "\n", out, count=1, flags=re.M)
        for number, line in enumerate(out.splitlines(), 1):
            for pattern, why in HAND:
                if pattern.search(line):
                    hand.append(f"{rel}:{number}: {why}")
        changed += 1
        if apply:
            path.write_text(out)
    definition = root / DEFINITION
    if apply and definition.exists():
        definition.unlink()
    print(f"{'rewrote' if apply else 'would rewrite'} {changed} files, {'deleted' if apply else 'would delete'} {DEFINITION}")
    print(f"{len(hand)} sites for hand:")
    print("\n".join(hand))
    return 0


if __name__ == "__main__":
    sys.exit(main())
