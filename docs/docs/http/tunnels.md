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
`Unavailable` with the failure.
