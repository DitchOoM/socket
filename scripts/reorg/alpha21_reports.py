"""The reports of migrate-alpha21.py: places a person must look at. A report reads and never edits; it names file:line and one line why.

S2  generated code: a processor that builds `Outcome` from the names of its package and class
S1  Kotlin source in a string that names `Outcome<X>` (the rewrites do not read strings)
A9  `withWorkers` of the HTTP/2 server options: the workers belong to the TransportConfig now (a text rewrite cannot find the call's config)
C1  bindHttp3 and bindHttp2 with a handler become `serve { }`
C2  serveHttp3 and serveHttp2
C3  `close(Shutdown.Immediate)` of a QUIC connection becomes `abort(code)`
C4  `abort(QuicError)`
C5  `is TransportFailure.X`: the cause of an end, or the reason of an open?
C6  servers with 0-RTT
C7  trust values with another shape
C8  WebTransportFailure and WebTransportRejected
C9  NotSent(why) and NoResponse(why) made by this code
C13 `connection.changeStandbyLink(...)` of a QUIC connection: it is on `connection.network`, which answers Moves or Stays (alpha23)
C14 `close(code, "text")` or `abort(code, reason = ...)` of a QUIC connection or a WebTransport session: text is a QuicCloseText / WebTransportCloseText now, and the code is the app's CloseCode (alpha23)
C12 `== ShutdownReport.Clean`, `ShutdownReport.Clean ->`: Clean is Confirmed or HandedOver now (alpha23)
C15 `OwnedEnd`: gone; an `Owned` answers a ShutdownReport, made by shutdownReportOf(unfinished) or handedOver() (@EngineApi, alpha23)
"""
import re

import kotlin_alpha21 as k

ROWS = {
    "S1": "Kotlin source inside a string that names Outcome<X>: the rewrites do not read strings",
    "S2": "a processor builds the type Outcome from strings (KotlinPoet): the second type argument by hand",
    "A9": "withWorkers of Http2ServerOptions moves to TransportConfig (the call's config argument)",
    "C1": "bindHttp3, bindHttp2 become serve { }: what stood in the block may have to run beside serve",
    "C2": "serveHttp3, serveHttp2: most need nothing",
    "C3": "close(Shutdown.Immediate) of a QUIC connection becomes abort(code): choose the code",
    "C4": "abort(QuicError): a QUIC error is no app code",
    "C5": "is TransportFailure.X: the cause of an end, or the reason of an open?",
    "C6": "servers with 0-RTT: the handler moves to acceptEachEarly",
    "C7": "LeafPins, ServerRoots, withHttp3Check, TlsDemand, ClientTrust.Anchors, VerifiersOnly: another value, an Outcome, or a marker",
    "C8": "WebTransportFailure, WebTransportRejected: two types come out of one",
    "C9": "NotSent(why), NoResponse(why) made here: choose the case",
    "C14": "close(code, \"text\") / abort(code, reason = ...): the code is the app's own CloseCode and a text is a QuicCloseText / WebTransportCloseText (made with .of(...), refused when too long), or none",
    "C12": "ShutdownReport.Clean is Confirmed or HandedOver: is ShutdownReport.Clean for nothing missing, the leaf for how sure",
    "C15": "OwnedEnd is gone: an Owned answers a ShutdownReport; OwnedEnd.of(unfinished) is shutdownReportOf(unfinished), OwnedEnd.Clean is shutdownReportOf(emptyList()), or handedOver() where nobody sees it arrive",
    "C13": "QuicConnection.changeStandbyLink(link) is (connection.network as QuicNetwork.Moves).changeStandbyLink(link): a when over connection.network says what a connection that stays does",
}


def scan(pattern, why, only_if=None, not_after=None):
    """A report of every place where `pattern` matches in the code."""
    rx = re.compile(pattern)

    def check(text, path, say):
        if only_if is not None and not re.search(only_if, text):
            return
        s = k.view(text, path)
        for m in rx.finditer(s):
            line = s[s.rfind("\n", 0, m.start()) + 1 : m.start()]
            if re.search(r"\b(?:fun|class|interface|object|import|typealias)\b[^=\n(]*$", line) or re.match(r"\s*import\b", line):
                continue
            if not_after and re.search(not_after, line):
                continue
            say(m.start(), why(m) if callable(why) else why)

    return check


def strings_with_outcome(text, path, say):
    if not path.endswith(".kt") or "Outcome<" not in text:
        return
    stripped = k.strip(text)
    for m in re.finditer(r'"[ \n]*"', stripped):
        body = text[m.start() : m.end()]
        for o in re.finditer(r"(?<![\w.])Outcome<", body):
            end, commas = k.generic_end(body, o.end() - 1)
            if end is not None and commas == 0:
                say(m.start() + o.start(), "Kotlin source in a string names Outcome<X>: give it a second type argument if it is code")
                break


def poet_outcome(text, path, say):
    """Generated code: a processor that builds the type from its names (KotlinPoet's `ClassName(package, "Outcome")`)."""
    if not path.endswith(".kt") or "Outcome" not in text:
        return
    for m in re.finditer(r'"com\.ditchoom\.outcome"\s*,\s*"Outcome"', text):
        say(m.start(), "builds the type Outcome from strings: it needs the second type argument by hand (a text rewrite cannot see it)")


def withworkers(text, path, say):
    if "Http2ServerOptions" not in text:
        return
    s = k.view(text, path)
    for m in re.finditer(r"\.withWorkers\s*\(", s):
        say(m.start(), "withWorkers of the HTTP/2 server options: set it on the TransportConfig of the call")


def pair_report(names):
    return re.compile("|".join(names))


REPORTS = {
    "S1": strings_with_outcome,
    "S2": poet_outcome,
    "A9": withworkers,
    "C1": None,  # alpha21_servers.c1_bind_still_old: it needs the call's block
    "C2": scan(r"(?<![\w$])serveHttp[23]\s*\(", "serveHttp2/serveHttp3: most need nothing; look at the ones that pass a handler"),
    "C3": scan(r"Shutdown\.Immediate", "close(Shutdown.Immediate) of a QUIC connection becomes abort(code): choose the code", only_if=r"QuicConnection|connectQuic", not_after=r"(?<!\.)\bshutdown\(\s*$"),
    "C4": scan(r"\.abort\(\s*(?:[\w.]*\.)?QuicError\b", "abort(QuicError): a QUIC error is no app code; use QuicAppErrorCode"),
    "C5": scan(r"\bis\s+(?:[\w.]*\.)?TransportFailure\.\w+", lambda m: f"{m.group(0)}: about an open (a case of NotOpened) or the cause of an end (End.Lost.cause)?"),
    "C6": scan(r"ServerEarlyData|\.withEarlyData\s*\(", "0-RTT on a server: the handler moves to acceptEachEarly on an EarlyQuicConnection"),
    "C7": scan(
        r"(?<![\w$])(?:LeafPins|ServerRoots|withHttp3Check|TlsDemand|ClientTrust\.Anchors|(?<=CertificateCheck\.)VerifiersOnly(?=\.of))(?![\w$])",
        lambda m: {
            "LeafPins": "LeafPins: the pin is another value now (KeyPins of a key, or ShortLivedCertificate for a hash)",
            "ServerRoots": "ServerRoots: gone, it is TrustedRoots",
            "withHttp3Check": "withHttp3Check: gone; withTls holds for all versions",
            "TlsDemand": "TlsDemand.AnyName and .Http3Check are gone",
            "VerifiersOnly": "VerifiersOnly needs @OptIn(InsecureTlsApi::class): nothing but the app's code checks the server",
            "ClientTrust.Anchors": "ClientTrust.Anchors(pem) is TrustedRoots.only(pem), which answers an Outcome",
        }[m.group(0)],
    ),
    "C8": scan(r"(?<![\w$])(?:WebTransportFailure|WebTransportRejected)(?![\w$])", "WebTransportFailure / WebTransportRejected: two types come out of one; choose the one for this place"),
    "C9": scan(r"(?<![\w$.])(?:[\w.]*\.)?(?:NotSent|NoResponse)\s*\(", "NotSent(why) / NoResponse(why) made here: its why is a RequestNotSent / ResponseLost case now; choose it", not_after=r"\bis\s+$"),
    "C13": scan(
        r"\.changeStandbyLink\s*\(",
        "changeStandbyLink moved off QuicConnection: `when (val n = connection.network) { is QuicNetwork.Moves -> n.changeStandbyLink(link); is QuicNetwork.Stays -> ... }`",
        only_if=r"QuicConnection|connectQuic|StandbyLink",
    ),
    "C14": scan(
        r"(?<![\w$])(?:close|abort)\(\s*(?:[\w.]*\w\([^()\n]*\)|[\w.]+)\s*,\s*\"|(?<![\w$])(?:close|abort)\([^()\n]*(?<![\w$])reason\s*=",
        "close/abort take no reason String now: the code is the app's own CloseCode, and a text goes as a QuicCloseText / WebTransportCloseText (`QuicCloseText.of(\"...\")` answers an Outcome; `.cut(message)` cuts on purpose), or the call that takes none",
        only_if=r"QuicAppErrorCode|WebTransportAppErrorCode|QuicConnection|WebTransportSession|connectQuic|connectWebTransport",
    ),
    "C15": scan(
        r"(?<![\w$])OwnedEnd(?![\w$])",
        "OwnedEnd is gone: the ends of an Owned answer a ShutdownReport, made by shutdownReportOf(unfinished), shutdownReportOf(emptyList()) for everything arrived, or handedOver() where nobody sees it arrive (com.ditchoom.transport, @EngineApi)",
    ),
    # Not a rewrite: `== X` to `is X` changes a `!=` and a `when` branch too, and only the person knows whether the leaf matters there.
    "C12": scan(
        r"(?<!is )(?<![\w.<:])(?<!: )(?:com\.ditchoom\.transport\.)?ShutdownReport\.Clean(?![\w.])",
        "ShutdownReport.Clean is Confirmed or HandedOver now: `is ShutdownReport.Clean` (`!is`, assertIs) for nothing missing, or the leaf for how sure; as a value, Clean.Confirmed only where nothing was sent or the arrival was seen, else handedOver()",
    ),
}
for name, fn in REPORTS.items():
    if fn is not None:
        k.REPORTS[name] = fn
    k.REPORT_ROWS[name] = ROWS[name]
