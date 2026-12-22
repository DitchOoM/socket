---
sidebar_position: 6
title: HTTP/3 first
---

# HTTP/3 first

`Versions.Http3First` makes [the client](./client.md) try HTTP/3 before TCP, for `https` origins, and fall back to HTTP/2 or HTTP/1.1 by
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

`Versions.Only(HttpVersion.Http3)` ignores all of it: it always dials QUIC and never falls back.

## Use it

```kotlin
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.NeitherConnected
import com.ditchoom.http.Versions
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.get
import com.ditchoom.http.client.httpClient
import com.ditchoom.http.h3.client.Http3Connector
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.transport.ConnectionScope

// The connector is how a client learns HTTP/3: it is internal for now, so the opt-in is in this one place.
@OptIn(InternalHttpApi::class)
fun ConnectionScope.clientWithHttp3(): HttpClient =
    httpClient(HttpSettings.Default.withConnector(Http3Connector(Quiche)).withVersions(Versions.Http3First))

suspend fun fetch(http: HttpClient) {
    when (val answer = http.get("https://example.com/", Bodies.Text)) {
        is HttpResult.Success -> println(answer.value) // over HTTP/3, or over TCP when that was first
        is HttpResult.NotSent -> {
            val why = answer.why
            if (why is NeitherConnected) println("HTTP/3: ${why.http3}, TCP: ${why.tcp}")
        }
        else -> println(answer)
    }
}
```

## Switch it off

Choose another version for the client or for one request; a request's own setting wins.

```kotlin
import com.ditchoom.http.Method
import com.ditchoom.http.Versions
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpRequest
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.send

val tcpOnly: HttpSettings = HttpSettings.Default.withVersions(Versions.Auto)

suspend fun overTcpThisTime(http: HttpClient) {
    val request = HttpRequest.of(Method.Get, "https://example.com/").withVersions(Versions.Auto)
    println(http.send(request, Bodies.Text))
}
```

Without a connector in the settings, `Http3First` is `Auto`: there is no QUIC to try.

## What it costs

A call over HTTP/3 through the client allocates 656 B more than the same exchange made on the HTTP/3 connection directly (C2; 1.9 KB without
C2), against 216 B for the call layer over HTTP/1.1 and 360 B over HTTP/2. A request with no content runs as one coroutine; one with content has
its upload beside it. The race costs the dial only: a call over an established connection pays nothing for it.

## Where it exists

JVM, Android, Apple and Linux have HTTP/3 (QUIC is quiche on all four). The browser and Node have no HTTP/3 connector, so `Http3First` is
`Auto` there. Interop is tested against two servers that share no code with this library: aioquic and quic-go, each answering GET, large
downloads, uploads, HEAD, 404, redirects, trailers, 200 requests on one connection and a GOAWAY, and a network that swallows QUIC.
