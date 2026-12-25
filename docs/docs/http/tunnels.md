---
sidebar_position: 2
title: Byte tunnels
---

# Byte tunnels

A tunnel is a connection's worth of bytes that an HTTP exchange opened and then handed over: an HTTP/1.1 `Upgrade` (RFC 9110
section 7.8), an HTTP/1.1 `CONNECT` (section 9.3.6), or an HTTP/2 extended CONNECT stream (RFC 8441). `:http-tunnel` opens
one over any `Transport` and answers a `BidiStream`, so the code that uses it does not care which version carried it.

```kotlin given="transport: Transport, scope: CoroutineScope"
import com.ditchoom.http.Authority
import com.ditchoom.http.ProtocolName
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.tunnel.Http1Tunnels
import com.ditchoom.http.tunnel.TunnelOpen
import com.ditchoom.http.tunnel.TunnelRefusal
import com.ditchoom.http.tunnel.TunnelRequest
import com.ditchoom.sansio.Transport
import kotlinx.coroutines.CoroutineScope

val tunnels = Http1Tunnels(transport, scope)   // Http2Tunnels(transport, scope) asks the same question of an HTTP/2 server
val request = TunnelRequest.Upgrade(Authority("example.com"), RequestTarget("/chat"), ProtocolName.WebSocket)
when (val opened = tunnels.open(request)) {
    is TunnelOpen.Opened -> {
        val stream = opened.stream
        stream.write { writeText("hello") }
        stream.closeWrite()          // HTTP/2: END_STREAM. HTTP/1.1 has no half-close below TCP's: see the KDoc
    }
    is TunnelOpen.Refused ->
        when (val why = opened.why) {
            is TunnelRefusal.Declined -> println("the server answered ${why.head.status.code}")
            TunnelRefusal.ExtendedConnectNotEnabled -> println("the HTTP/2 server did not enable RFC 8441")
            else -> println("no tunnel: $why")
        }
}
```

A refusal is a value, never an exception: the server's status is in `Declined`, an HTTP/2 server that did not send
`SETTINGS_ENABLE_CONNECT_PROTOCOL` is `ExtendedConnectNotEnabled` (nothing was sent), and a connection that ended first is
`Unavailable` with the failure. So is a server that does not answer: 15 seconds after the request went out, whatever interim answers came
meanwhile, the open ends with `Unavailable(DeadlinePassed)`. Both openers take another wait as `answerWait`, for a proxy that
dials for a long time before it answers a `CONNECT`, say: `Http1Tunnels(transport, scope, answerWait = Deadline.Within(1.minutes))`. It is a
wait of its own, which neither the connect limit nor an HTTP/2 connection's `readPolicy` changes.

## One HTTP/2 connection for requests and tunnels

An HTTP/2 tunnel is a stream of an `Http2Connection` (`:http`), so a request and a tunnel share one connection, one set of
SETTINGS and one stream limit. `Http2Tunnels(transport, scope)` dials a connection of its own at the first `open`;
`Http2Tunnels(connection, scope)` opens tunnels on a connection you already have, next to its requests, and leaves it
running when the opener is closed.

```kotlin given="connection: Http2Connection, scope: CoroutineScope, request: RequestHead"
import com.ditchoom.http.Authority
import com.ditchoom.http.ProtocolName
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.h2.client.Http2Connection
import com.ditchoom.http.tunnel.Http2Tunnels
import com.ditchoom.http.tunnel.TunnelOpen
import com.ditchoom.http.tunnel.TunnelRequest
import kotlinx.coroutines.CoroutineScope

val call = connection.send(request)                                   // a request on the connection
val tunnels = Http2Tunnels(connection, scope)                         // and a tunnel on the same connection
val chat = TunnelRequest.Upgrade(Authority("example.com"), RequestTarget("/chat"), ProtocolName.WebSocket)
when (val opened = tunnels.open(chat)) {
    is TunnelOpen.Opened -> opened.stream.closeWrite()
    is TunnelOpen.Refused -> println("no tunnel: ${opened.why}")
}
```

Without the opener, `connection.tunnel(ExtendedConnect(...))` answers an `Http2Tunnel`: an exchange whose `body` is your
direction and whose `response()` is the server's answer (a 2xx opened it; any other status is the refusal). A tunnel asked for
before the server's SETTINGS were read waits for them; a server that did not enable the method fails the call with
`ExtendedConnectNotEnabled` and nothing is sent. A tunnel that finds every stream in use waits at most
`Http2Options.slotWait`, then fails `Busy(HttpBusy.Streams)` (`TunnelRefusal.Busy` from the opener).
