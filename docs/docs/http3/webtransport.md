---
sidebar_position: 2
title: WebTransport
---

# WebTransport

WebTransport (RFC 9220 + draft-ietf-webtrans-http3) runs sessions over an HTTP/3 connection. A session has its own streams, in both
directions, and its own datagrams: a multiplexed alternative to WebSocket on QUIC, which a browser's page speaks too.

There is one model of it, in the `webtransport` module (`com.ditchoom.webtransport`), for a client, for a server and for a browser's page.
What differs is the engine: `http3` brings one over QUIC, and a browser has its own.

## A client

`connectWebTransport` takes an engine and a URL, in the three forms every dial here has. The block form closes the session when its block ends:

```kotlin
import com.ditchoom.http.h3.webtransport.Http3WebTransport
import com.ditchoom.webtransport.WebTransportAppErrorCode
import com.ditchoom.webtransport.connectWebTransport

connectWebTransport(Http3WebTransport(Quiche), Url.Https("https://example.com/wt")) { // this: WebTransportSession
    open().fold(
        { stream ->
            stream.write { writeText("ping") }
            stream.closeWrite()
            stream.readEach { println(readString()) }
        },
        { why -> println("no stream: $why") }, // the session ended, or the deadline passed
    )
    close(WebTransportAppErrorCode(7u))
}.fold({ }, { println("no session: $it") })
```

The end of the block and `close(code)` lose nothing that was finished. The session takes no new stream, what you wrote and ended with
`closeWrite()` arrives, and only then the peer is told that the session is closed. That takes ten seconds at most (`Shutdown.DEFAULT_WITHIN`):
what the peer has not acknowledged by then is cut, and the `ShutdownReport` of the connection lists it as a `WebTransportUnfinished`. A stream you
did not finish ends with the session. `close(code, within)` answers a `ShutdownReport`: `Clean.HandedOver(1)` when the session ended in order (nothing is missing, and neither a browser nor the session's close sees the acknowledgement of its streams' bytes: the connection's report counts those), or `Incomplete` with a `WebTransportSessionCut`
when it came to its limit, or when the session had been cut before; `awaitEnd()` says how the session ended. `abort(code)` closes the session at once and
cuts what is on its way. The code is your own type, a `CloseCode` (the peer reads it with `end.closedWith<ChatClose>()` for a `ChatClose` enum of yours); the message of the session's close, at most 1024 bytes of UTF-8, goes only by `close(code, text)` with a `WebTransportCloseText`, and a longer one is refused typed (`TextRefused.TooLong`) before anything closes. Datagrams may be lost, as always. A block that throws is cut at once, unless you chose another `OnThrow`.
In a browser the page tells us when a finished stream has arrived, so the same holds there, but it does not say what was cut at the limit.
Safari is the exception: it calls a stream finished before the server has it, and its close can cut the end of it. For a page in Safari, let the server close,
or have it answer that it has everything before the page closes.

Arrived means that the peer's machine has acknowledged the bytes, not that its app has read them. A browser drops what its page has not read when it
is told of the close. So when a server sends to a page, let the page close once it has read to the finish, or have it answer that it has everything.

`connectWebTransport` answers `Outcome<R, SessionNotOpened>`, and a `when` over it needs no `else`:

```text
SessionNotOpened
+-- NoConnection        why: NotOpened (the dial's own reason, whole: no network, untrusted, an owner that ended)
+-- Refused             status (the server answered the CONNECT with a status that is no 2xx: 401 is not 404)
+-- CannotWebTransport  PeerDoesNotSupport, PeerSessionLimit, SessionLimitReached, ConnectionGoingAway, SettingsDeadlinePassed, ConnectDeadlinePassed
+-- Ended               end (the connection, or the CONNECT's stream, ended before there was a session)
+-- BadSetup            NotEnabledLocally, DialCheckNotPossible, PinsAfterTheHandshake, ProtocolUnencodable
\-- NotKnown           ProtocolMismatch, MalformedConnectResponse, PlatformFailed, Unnamed
```

Whether another try is any use is `kind.retry`; the case says what to change when it is not (`BadSetup`: your call; `Refused`: the server). The cases
inside `CannotWebTransport`, `BadSetup` and `NotKnown` may grow, so a `when` that lists cases also names the group.

On an owner, a session lives until a side ends it or the owner does:

```kotlin
import com.ditchoom.http.h3.webtransport.Http3WebTransport
import com.ditchoom.transport.connectionScope
import com.ditchoom.webtransport.connectWebTransport

suspend fun hello() =
    connectionScope {
        val session = connectWebTransport(Http3WebTransport(Quiche), Url.Https("https://example.com/wt")).orReturn { return@connectionScope }
        session.datagrams.send("ping".toReadBuffer())
        println(session.awaitEnd())
    }
```

In a browser the call is the same and the engine is `BrowserWebTransport()`. An app for several platforms chooses the engine in one place
and shares everything after it.

What only a native client can say is `Http3WebTransportOptions`: QUIC's options, extra request headers, how long the server may take to
answer (15 seconds by default). What every client can say is `WebTransportOptions`: the protocols it offers and pinned certificate hashes.

## A server

A server gets each session a client asks for as a `WebTransportOffer` and answers it: `accept { }` runs a block with the session, `refuse(status)`
answers a 4xx or 5xx. The offer says the path, the `origin` of the page that asks and the protocols it offers.
Check the origin when only your own pages may connect: a browser lets any page dial.

`accept` and `refuse` answer `Outcome<…, OfferNotTaken>`: `AlreadyAnswered`, `ProtocolNotOffered(name)`, `AnswerNotSendable(violation)`, `NotAnErrorStatus(status)`
(each of these four sent nothing, so the offer is still open and the call is the one to change) and `ClientGone(end)` (the client reset the request or its connection ended).
The cases are closed: a `when` over the answer needs no `else`.

`serveWebTransport` serves nothing else. It takes a QUIC listener and not a port, so it also serves a listener that has no
port of its own, one a relay hands out:

```kotlin given="identity: TlsIdentity"
import com.ditchoom.http.Status
import com.ditchoom.http.h3.Http3Alpn
import com.ditchoom.http.h3.server.forWebTransportServer
import com.ditchoom.http.h3.server.serveWebTransport
import com.ditchoom.webtransport.WebTransportOrigin

bindQuic(
    Quiche,
    at = BindTo.Ephemeral,
    alpn = Alpn(Http3Alpn),
    tls = QuicTlsConfig.of(identity),
    options = QuicServerOptions.Default.forWebTransportServer(),
) {
    serveWebTransport { offer ->
        val ours = offer.origin == WebTransportOrigin.Present("https://example.com")
        if (offer.path == "/wt" && ours) {
            offer.accept { // this: WebTransportServerSession
                acceptEach { stream -> stream.readEach { println(readString()) } }
            }
        } else {
            offer.refuse(Status.Forbidden)
        }
    }
}
```

A server that answers HTTP/3 requests on the same port is `bindHttp3` whose `serve` has an `onWebTransport`, which gets the same offers:

```kotlin given="identity: TlsIdentity"
import com.ditchoom.http.Status
import com.ditchoom.http.h3.server.H3ServerSettings
import com.ditchoom.http.h3.server.bindHttp3
import com.ditchoom.http.h3.server.withHttp3
import com.ditchoom.http.h3.webtransport.WebTransportLimits
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.http.server.HttpServerOptions

bindHttp3(
    Quiche,
    BindTo.Ephemeral,
    QuicTlsConfig.of(identity),
    HttpServerOptions.Default.withHttp3(H3ServerSettings.Default.withWebTransport(WebTransportUse.On(WebTransportLimits.Default.withSessions(4u)))),
) {
    serve(onWebTransport = { offer -> offer.accept { awaitEnd() } }) { respond(Status.NotFound) }
}
```

`WebTransportLimits` is what one connection carries: `sessions` is how many at once, one by default.

## Serving browsers without a CA

A browser can reach a server with no DNS name and no CA-issued certificate through
`serverCertificateHashes`, provided the certificate is ECDSA P-256 and valid for at most 14 days.
`peerCertificates` mints one; hand its `hash` to the browser over your own signalling channel:

```kotlin given="signalling: Signalling"
import com.ditchoom.http.Status
import com.ditchoom.http.h3.server.bindHttp3
import com.ditchoom.quic.trust.PeerCertificateSupport

when (val certificates = Quiche.peerCertificates) {
    is PeerCertificateSupport.Available -> certificates.mint().use { certificate ->
        signalling.publish(certificate.hash) // browser: { algorithm: "sha-256", value: <hash bytes> }
        certificate.withIdentity { identity ->
            bindHttp3(Quiche, BindTo.Ephemeral, QuicTlsConfig.of(identity)) {
                serve(onWebTransport = { offer -> offer.accept { awaitEnd() } }) { respond(Status.NotFound) }
            }
        }
    }
    PeerCertificateSupport.Unavailable -> Unit // no QUIC server on this platform
}
```

The certificate never renews itself. Mint a successor before `renewAt(lead)` and publish both hashes
while both are valid. `PeerCertificateValidity.of(duration)` picks a shorter lifetime; one longer than 14
days cannot be constructed. The private key stays in memory until `close()`, and the TLS stack is given it
in memory too: it is never in a file.

## Streams

A session is the io streams' own shape. `open()` and `openUni()` answer an `Outcome`: a stream, yours until both its
directions ended, or why there is none (`StreamNotOpened`), and the peer's streams come to `acceptEach { }` and `acceptUniEach { }`, each living as long as its block. None ever
carries a 0-RTT replay: a session exists only after its request was answered. A stream reads and writes with the verbs of every stream here
(`write`, `read`, `readEach`, `closeWrite`), so code over `ByteIn` and `ByteOut` takes one as it is.

Reads lend the stream's bytes: they are valid only while the block runs, and a use after it throws. `Lent.copy()` keeps what must outlive the block.

`reset(code)` ends the sending direction and `stop(code)` the receiving one. The code is a `WebTransportAppErrorCode`, the
browser's `WebTransportError.streamErrorCode`; it is mapped into HTTP/3's code space as the draft's section 4.4 says, and a peer's own comes
back as `End.PeerReset(code)`. A reset right after the first write can overtake it, and then the peer never hears of the stream. A stream cut because its session ended reads as the session's end, never as a finished stream; the bytes that had
arrived before a clean close stay readable.

## A protocol of your own on a session's streams

A sans-io protocol (a `Machine` in a `Session`, as MQTT is) runs on a `Transport`. `streamTransport()` is a session's, the same call as a QUIC
connection's: every run of the protocol opens a stream, and a reconnect gets the next stream of the same WebTransport session.

```kotlin
import com.ditchoom.http.h3.webtransport.Http3WebTransport
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Session
import com.ditchoom.webtransport.connectWebTransport
import com.ditchoom.webtransport.streamTransport

@OptIn(ExperimentalSansIoApi::class)
suspend fun run(protocol: Session) =
    connectWebTransport(Http3WebTransport(Quiche), Url.Https("https://example.com/wt")) {
        println(protocol.runOn(streamTransport()))
    }
```

The machine's codes are the application's 32-bit numbers. In a browser two things are unknown to the page, and the protocol is told so: how many
streams the server allows (a run at the limit waits), and the code of a reset the browser reports without one (`EndCode.None`, not a code 0).

## Datagrams

`session.datagrams` sends and receives unreliable datagrams (RFC 9297), as a `Datagrams.OnePeer` like a UDP socket's. A session cannot exist
without them: a connection whose peer did not agree to datagrams answers `PeerDoesNotSupport`. `send(...)` never suspends and answers
`DatagramSend.Sent` or why it dropped the datagram (`Full`, `TooBig`, `Closed`). What is received waits in a bounded ring, and its bytes are lent
while the block runs:

```kotlin given="session: WebTransportSession"
import com.ditchoom.io.datagram.receiveEach
import com.ditchoom.webtransport.WebTransportSession

session.datagrams.send("ping".toReadBuffer())
session.datagrams.receiveEach { println(it.payload.readInt()) }
```

`datagrams.close()` ends the datagrams only; the session and its streams go on.

## How a session ends

A session ends once and says so once: `awaitEnd()` answers an `End`, and `close(code)` answers how the session really ended, which may be the
peer's close that was faster.

| `End` | What happened |
|---|---|
| `PeerClosed(code, reason)` | the peer closed the session, with its code and reason |
| `WeClosed(code, reason)` | this side did |
| `PeerReset(code)` | the peer cut the session without a close |
| `Violated` | the peer broke the protocol |
| `Lost`, or the connection's own end | the connection under the session is gone |

A lost connection never looks like a clean close. A browser tells less: there a lost connection is `Lost` without a cause.

A server that wants a session to wind down calls `drain()`: the peer's `awaitDrain()` returns, it opens nothing new, and what runs goes on until a side closes.
A client does the same by ending the session's owner gracefully. `awaitDrain()` fails with the session's end if that comes first.

```kotlin given="session: WebTransportServerSession"
import com.ditchoom.webtransport.WebTransportServerSession

session.drain()                    // the client opens nothing new
println(session.awaitEnd())        // and closes when it is done
```

### Sessions belong to their connection

A session is owned by the HTTP/3 connection it runs on. When that connection ends gracefully (its owner's shutdown, `close(Shutdown.Graceful())`,
or a server's `stopAccepting()`), every session on it is asked to wind down with `WT_DRAIN_SESSION` and the connection takes no new
session. The sessions go on until the app ends them, within the limit; the end waits for them. A session still open at the limit, or
cut by an immediate end, is listed in the `ShutdownReport` as a `WebTransportUnfinished`: the sessions (by their CONNECT stream) with
the streams that still owed the peer bytes, and the datagrams that never left. So is a session whose own end reached its limit with something
undelivered. A connection whose sessions all ended with everything delivered is not listed.

A session on a connection that somebody else owns (the connection's own engine below, or a browser) is listed by its owner as a
`WebTransportSessionCut`, with the reason, when it was cut, reset by the peer or lost. One that a side closed is clean.

## Several sessions on one connection

`Http3WebTransport` gives each session a connection of its own. An app that holds an HTTP/3 connection opens sessions on it
through the connection's own engine. This is HTTP/3's direct API, which is `@ExperimentalHttpApi`:

```kotlin
import com.ditchoom.http.h3.client.connectHttp3
import com.ditchoom.http.h3.webtransport.WebTransportLimits
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.http.h3.webtransport.webTransportEngine
import com.ditchoom.webtransport.connectWebTransport

connectHttp3(
    Quiche,
    Origin.Https("example.com", 443),
    webTransport = WebTransportUse.On(WebTransportLimits.Default.withSessions(4u)),
) {
    val engine = webTransportEngine()
    connectWebTransport(engine, Url.Https("https://example.com/chat")) { awaitEnd() }
    connectWebTransport(engine, Url.Https("https://example.com/files")) { awaitEnd() }
}
```

## Next Steps

- [HTTP/3](./intro) — the request/response layer beneath WebTransport
- [QUIC: Connections & Streams](../quic/connection) — the stream model WebTransport streams inherit
