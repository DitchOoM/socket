---
sidebar_position: 6
title: HTTP/3 first
---

# HTTP/3 first

`HttpSettings.withHttp3(engine)` makes [the client](./client.md) try HTTP/3 before TCP, for `https` origins, and fall back to HTTP/2 or HTTP/1.1 by
itself. Nothing else about the calls changes: the same verbs, redirects, bodies and results.

## What it does

QUIC dials alone for 250 ms. If it is up by then, the origin is HTTP/3 and TCP never dials. If not, TCP dials beside it, or at once if QUIC
already failed. The first connection that is up carries the calls, and the other dial is given up: its socket and its coroutine end with it.
No request is ever sent on both. Calls that arrive meanwhile wait for the one race.

## When it falls back, and for how long it remembers

Whenever TCP is first: no answer to UDP (a network that swallows QUIC), a refusal, or a handshake slower than TCP's. The client then
remembers the origin for its own life: calls go over TCP alone for one minute, then QUIC is tried again; each further loss doubles the
pause, one hour at most. One later HTTP/3 win clears it. An address the dial check refuses is refused for TCP too, so the fallback never
goes round the check. If neither connects, the call is `NotSent` with `NeitherConnected`, which names both failures.

`withHttp3Only` ignores all of it: it always dials QUIC and never falls back.

## Use it

Two dependency lines and one call add HTTP/3 to the client. The module is an adapter, so an app that does not use HTTP/3 carries none of its code, and the QUIC engine stays the app's own choice.

```kotlin skip="Gradle build script"
dependencies {
    implementation("com.ditchoom:http-quic")  // withHttp3; brings :http and :http3
    implementation("com.ditchoom:quic-quiche") // the QUIC engine (Quiche)
}
```

One line adds HTTP/3 to the client's settings. The QUIC engine goes with it, so there is no way to ask for HTTP/3 and not have it.

```kotlin
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.get
import com.ditchoom.http.client.httpClient
import com.ditchoom.http.quic.withHttp3
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.transport.ConnectionScope

suspend fun fetch(owner: ConnectionScope) {
    val http = owner.httpClient(HttpSettings.Default.withHttp3(Quiche))
    when (val answer = http.get("https://example.com/", Bodies.Text)) {
        is HttpResult.Success -> println(answer.value) // over HTTP/3, or over TCP when that was first
        is HttpResult.NotSent -> println(answer.why) // NeitherConnected names the HTTP/3 and the TCP failure
        else -> println(answer)
    }
}
```

`withHttp3Only(Quiche)` is the same without the fallback: every call goes over HTTP/3, and a server that cannot be reached over QUIC is `NotSent`.

## Which servers it trusts

`HttpSettings.withTls` says how a server is checked, for every origin or for one, and it holds for HTTP/1.1, HTTP/2 and HTTP/3 alike: an
authority of your own, a pinned key, a verifier. No network that keeps QUIC back brings the client to a server checked in another way.

```kotlin
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.quic.withHttp3
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.TrustedRoots

fun settings(
    internal: Origin.Https,
    ourAuthority: TrustedRoots.Only,
): HttpSettings =
    HttpSettings.Default
        .withHttp3(Quiche)
        .withTls(internal, TlsConfig.Default.withCertificateCheck(CertificateCheck.Required.Default.withRoots(ourAuthority)))
```

The last word is the only one, for every origin and for each. The options that `withHttp3` and `withHttp3Only` take are `Http3QuicOptions`: the tuning
and the resumption of the QUIC connections, and no setting for a check or for a client certificate, so a second word on it does not compile.
(Before alpha22 they were the QUIC client's own `QuicClientOptions`, and a check in them compiled and threw `HttpSettingOutOfRange` when the client was made.)

A client certificate (`TlsConfig.withClientIdentity`) is shown over TCP only for now, so an origin with one is reached over HTTP/2 or HTTP/1.1.
With `withHttp3Only` the call fails with `TlsNotPossible`; with `withHttp3`, `NeitherConnected.http3` gives that reason if TCP fails too.

## Switch it off

For the client, leave `withHttp3` out of its settings, or name the versions it may use, here HTTP/1.1 and HTTP/2 only (`Versions.Auto`). The versions are a setting of the client, not of one request: a client for the calls that may use HTTP/3 and a second one for the rest share nothing but their owner.

```kotlin
import com.ditchoom.http.Versions
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.httpClient
import com.ditchoom.transport.ConnectionScope

fun overTcpOnly(net: ConnectionScope): HttpClient = net.httpClient(HttpSettings.Default.withVersions(Versions.Auto))
```

## What it costs

A call over HTTP/3 through the client allocates 656 B more than the same exchange made on the HTTP/3 connection directly (C2; 1.9 KB without
C2), against 216 B for the call layer over HTTP/1.1 and 360 B over HTTP/2. A request with no content runs as one coroutine; one with content has
its upload beside it. The race costs the dial only: a call over an established connection pays nothing for it.

## Where it exists

`withHttp3` takes a `QuicEngine`, and where the library has none there is nothing to pass: the compiler answers, not a fallback at run time.
`Quiche` is the engine on the JVM, Android, Apple and Linux. The browser, Node and wasm have no QUIC engine, so a call to it does not compile
there; build the client's settings without it, and the client speaks HTTP/1.1 and HTTP/2 as before.

Interop is tested against two servers that share no code with this library: aioquic and quic-go, each answering GET, large downloads, uploads,
HEAD, 404, redirects, trailers, 200 requests on one connection and a GOAWAY, and a network that swallows QUIC.
