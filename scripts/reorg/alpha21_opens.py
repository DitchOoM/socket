"""B4 of migrate-alpha21.py, and the report B11, for step 5 of the alpha21 plan: an open and a bind name their failures.

B4   `assertIs<TransportFailure.X>(assertIs<NotOpened>(e).why)` is `assertIs<NotOpened.<Group>.<Case>>(e)`, and the same for `NotBound` and
     `TransportFailure.Listen.X` (the way a test reads why a connect or a bind failed)
B11  `.why` of a `NotOpened` or a `NotBound`, any other way: there is no `why` now, the case is the reason (report only)
"""
import re

import alpha21_calls as c
import kotlin_alpha21 as k

OPEN = {
    "Connect.Refused": "TurnedAway.PortClosed",
    "Connect.ResetWhileConnecting": "TurnedAway.Reset",
    "Connect.HandshakeClosedByPeer": "TurnedAway.HandshakeClosedByPeer",
    "Connect.HandshakeClosedByPeerApplication": "TurnedAway.HandshakeClosedByPeerApplication",
    "Connect.NetworkUnreachable": "NoNetwork.NetworkUnreachable",
    "Connect.NoAllowedNetwork": "NoNetwork.NoAllowedNetwork",
    "Connect.LinkLost": "NoNetwork.LinkLost",
    "Connect.HostUnreachable": "NoAnswer.HostUnreachable",
    "Connect.OsTimedOut": "NoAnswer.Silent",
    "Timeout.Connect": "NoAnswer.Silent",
    "Timeout.CheckingAddress": "NoAnswer.Silent",
    "Timeout.Handshake": "NoAnswer.Silent",
    "Timeout": "NoAnswer.Silent",
    "Connect.AccessDenied": "NotAllowed.SystemForbids",
    "Connect.NotAllowed": "NotAllowed.DialRefused",
    "Connect.OutOfMemory": "NothingLeft.OutOfMemory",
    "Connect.DescriptorsExhausted": "NothingLeft.DescriptorsExhausted",
    "Connect.NoLocalPort": "NothingLeft.NoLocalPort",
    "UnknownHost": "NameNotFound",
    "UnknownHost.NoAddress": "NameNotFound.NoAddress",
    "UnknownHost.ResolveFailed": "NameNotFound.ResolveFailed",
}
BIND = {
    "Listen.AddressInUse": "PortTaken.AddressInUse",
    "Listen.AddressNotLocal": "NoSuchAddress.AddressNotLocal",
    "Listen.NoAllowedNetwork": "NoSuchAddress.NoAllowedNetwork",
    "Listen.PermissionDenied": "NotAllowed.SystemForbids",
    "Listen.ChoosesNoNetwork": "BadSetup.ChoosesNoNetwork",
    "UnknownHost": "NoSuchAddress.NoAddress",
}
TABLES = {"NotOpened": OPEN, "NotBound": BIND}

PATTERN = re.compile(r"assertIs<(?:com\.ditchoom\.transport\.)?TransportFailure\.([\w.]+)>\(\s*assertIs<(?:com\.ditchoom\.transport\.)?(NotOpened|NotBound)>\(")


def b4_assert_cases(text, path, say):
    if "assertIs<" not in text or "TransportFailure" not in text:
        return text
    s = k.view(text, path)
    edits = []
    for m in PATTERN.finditer(s):
        case = TABLES[m.group(2)].get(m.group(1))
        if case is None:
            continue
        inner_open = m.end() - 1
        inner_close = c.matching(s, inner_open)
        if inner_close < 0 or not s.startswith(".why", inner_close + 1) or re.match(r"\w", s[inner_close + 5 : inner_close + 6] or " "):
            continue
        if not re.match(r"\s*\)", s[inner_close + 5 :]):
            continue
        edits.append((m.start(), inner_close + 5, f"assertIs<{m.group(2)}.{case}>(" + text[m.end() : inner_close]))
    return k.apply(text, edits) if edits else text


def b11_why_of_open(text, path, say):
    if not path.endswith((".kt", ".md")) or not re.search(r"\bNot(?:Opened|Bound)\b", text):
        return
    s = k.view(text, path)
    for m in re.finditer(r"\bNot(?:Opened|Bound)\b>?[^\n]{0,60}?\.why\b", s):
        say(m.start(), "NotOpened and NotBound have no `why` now: the case is the reason (NotOpened.<Group>.<Case>, NotBound.<Group>.<Case>)")


k.register("B4", b4_assert_cases, False, "assertIs<TransportFailure.X>(assertIs<NotOpened>(e).why) is assertIs<NotOpened.Group.Case>(e); the same for NotBound")
k.REPORTS["B11"] = b11_why_of_open
k.REPORT_ROWS["B11"] = "`.why` of a NotOpened or a NotBound: the case is the reason now"
