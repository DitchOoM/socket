"""B9 of migrate-alpha21.py, and the report B1, for step 3 of the alpha21 plan: the byte streams name their failures.

B9  `DecodeRejected` is `NotDecoded`; it, `PartAlreadyRead`, `HalfCloseNotOnTheWire` and `LengthMismatch` are in `com.ditchoom.outcome`
B1  an override that answers `Failure` where the stream types now say which (`closeWrite`, `failure(thrown)`, ...): report only
B10 `.thrown` of a `NotDecoded` is `.cause`: report only
"""
import re

import alpha21_names as n
import kotlin_alpha21 as k

OUTCOME = "com.ditchoom.outcome."
MOVED = {
    "PartAlreadyRead": ("com.ditchoom.io.", "PartAlreadyRead"),
    "HalfCloseNotOnTheWire": ("com.ditchoom.tcp.", "HalfCloseNotOnTheWire"),
    "DecodeRejected": ("com.ditchoom.io.", "NotDecoded"),
    "LengthMismatch": ("com.ditchoom.http.", "LengthMismatch"),
}


def move_import(text, old, new):
    """`import old` becomes `import new`, or goes when the file has `new` already; the lines around it stay."""
    if re.search(rf"^import {re.escape(new)}[ \t]*$", text, re.M):
        return re.sub(rf"^import {re.escape(old)}[ \t]*\n", "", text, flags=re.M)
    return re.sub(rf"^import {re.escape(old)}[ \t]*$", f"import {new}", text, flags=re.M)


def sees(text, package, name):
    """Whether the file can mean [package]'s [name] by the short name: it imports it, or all of the package, or is in it. Else the name is the app's own."""
    p = re.escape(package.rstrip("."))
    return re.search(rf"^(?:import {p}\.(?:{name}|\*)|package {p})[ \t]*$", text, re.M) is not None


def b9_moved_cases(text, path, say):
    if not any(old in text for old in MOVED):
        return text
    for old, (package, new) in MOVED.items():
        if old not in text or not (sees(text, package, old) or package + old in text):
            continue
        text = move_import(text, package + old, OUTCOME + new)
        text, _ = n.code_edits(text, path, rf"(?<![\w$.]){package.replace('.', chr(92) + '.')}{old}(?![\w$])", lambda m, new=new: OUTCOME + new)
        if old != new:
            text, _ = n.code_edits(text, path, rf"(?<![\w$.]){old}(?![\w$])", lambda m, new=new: new)
        if path.endswith(".kt") and re.search(rf"(?<![\w$.]){new}(?![\w$])", k.view(text, path)):
            text = k.with_import(text, OUTCOME + new)
    return text


OVERRIDES = re.compile(
    r"override\s+(?:suspend\s+)?fun\s+(?:<[^>]*>\s*)?(closeWrite|trySend|tryFinish|awaitRoom|confirmed|failure|failureOf)\s*\([^)]*\)\s*:\s*"
    r"(?:Outcome<[^<>]*(?:<[^<>]*>)?[^<>]*,\s*Failure>|Failure\??)"
)


def b1_overrides(text, path, say):
    if not path.endswith(".kt"):
        return
    s = k.view(text, path)
    for m in OVERRIDES.finditer(s):
        say(
            m.start(),
            f"override of {m.group(1)} answers Failure: the stream types name the failures now "
            "(TransferFailed, CloseWriteFailed, TrySendFailed, End), so the override must answer a type that fits",
        )


def b10_thrown(text, path, say):
    if "NotDecoded" not in text and "DecodeRejected" not in text:
        return
    s = k.view(text, path)
    for m in re.finditer(r"\.thrown\b", s):
        say(m.start(), "`thrown` of a NotDecoded is `cause` now (if this is a NotDecoded; the exception the decoder threw)")


k.register("B9", b9_moved_cases, False, "DecodeRejected is NotDecoded; NotDecoded, PartAlreadyRead, HalfCloseNotOnTheWire, LengthMismatch are in com.ditchoom.outcome")
for name, fn, row in (
    ("B1", b1_overrides, "an override that answers Failure where the stream types now say which: closeWrite, trySend, tryFinish, awaitRoom, confirmed, failure(thrown)"),
    ("B10", b10_thrown, "`.thrown` of a NotDecoded is `.cause`"),
):
    k.REPORTS[name] = fn
    k.REPORT_ROWS[name] = row
