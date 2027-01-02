---
id: udp
title: UDP
sidebar_label: UDP
---

UDP sends single messages, datagrams. Each one arrives whole or not at all, maybe twice, maybe after a later one. There is no connection: nobody says hello, and nobody says
goodbye. The module is `com.ditchoom:udp`, for JVM, Android, Apple, Linux and Node.js; a browser has no UDP.

## One peer: `openUdp`

```kotlin
import com.ditchoom.io.datagram.receive
import com.ditchoom.udp.openUdp

openUdp(Dial("time.example.com", 9000)) {          // this: OnePeerDatagramChannel
    send("what time is it".toReadBuffer())
    receive { println("${it.peer} says ${it.payload.readString()}") }
}.orReturn { return Outcome.failed(it) }          // UdpNotOpened
```

`openUdp` tells the system whom the socket talks to and sends nothing. So an `Ok` does not say that anybody listens there. `UdpNotOpened` holds the reasons of a TCP connect that need no peer to answer:
no such name, no network, not allowed, nothing left to open a socket with. "Nobody answered" and "the peer turned it away" are not among them.

## Many peers: `bindUdp`

```kotlin
import com.ditchoom.io.datagram.receiveEach
import com.ditchoom.udp.bindUdp

bindUdp(BindTo.anyAddress(Port(9000))) {           // this: AnyPeerDatagramChannel
    receiveEach { send(it.peer, it.payload.copy()) }          // echo each datagram to whoever sent it
}.orReturn { return Outcome.failed(it) }          // NotBound
```

`BindTo.Ephemeral`, the default, takes a free port. Multicast is `bindUdpMulticast`.

## A received datagram is lent

`payload` is valid only inside the block. Read what you need there, or `copy()` it; see [Memory: who owns a buffer](../core-concepts/memory-ownership).

## A send never waits

`send` answers at once, with a `DatagramSend`:

| Answer | What it means | `kind` |
|---|---|---|
| `Sent` | the system has it. It can still be lost on the way | |
| `Dropped.Full` | no room now; send again later | `Busy` |
| `Dropped.TooBig` | larger than `maxPayload`; never send it again as it is | `WrongCall` |
| `Dropped.Unreachable` | no way to the peer now, or its host said that nobody listens there | `NoConnection` |
| `Dropped.Closed` | the socket is closed | `Stopped` |
| `Failed(error)` | the system refused it: no permission, a source address the machine does not have, an unknown error | `Declined`, `WrongCall`, `Unexpected` |

```kotlin given="channel: OnePeerDatagramChannel, payload: ReadBuffer"
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.outcome.Failure
import com.ditchoom.transport.datagram.OnePeerDatagramChannel

when (val sent = channel.send(payload)) {
    DatagramSend.Sent -> println("on its way")
    is Failure -> println("${sent.kind}: $sent")
}
```

A drop is not an error of your program. If a message has to arrive, number it, wait for an answer and send it again, or use QUIC, which does that for you and has
datagrams too.

## Ending

The block form closes the socket when the block ends. A socket opened on an owner (`connectionScope { val channel = bindUdp()... }`) ends with the owner, or with
`channel.close(Shutdown.Graceful())`, which returns when the port is free again.

## Testing

Write your protocol against `Datagrams.OnePeer` or `Datagrams.AnyPeer`. Over real UDP two sockets on `BindTo.loopback(LocalPort.Ephemeral)` are enough for a test. `FakeNetwork.udp`
gives a test two fake sockets with delay, loss and reordering on virtual time; it has a small type of its own, `FakeDatagramPort`, so your code needs a thin layer between.
