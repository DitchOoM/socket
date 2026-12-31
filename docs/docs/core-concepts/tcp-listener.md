---
sidebar_position: 2
title: TCP Listener
---

# TCP Listener

`bindTcp(BindTo.anyAddress(port))` listens for inbound TCP connections and answers an `Outcome`: the `TcpListener`, or
`NotBound`. Its block form unbinds when the block returns; `serve { }` runs a handler per accepted
connection, with the connection as its receiver, and a handler that throws ends only its own connection.

```kotlin
bindTcp(BindTo.anyAddress(Port(7000)), ServerTls.Plaintext) {
    serve {                                    // this: TcpConnection, one per accepted connection
        val line = read { readString() }.orReturn { return@serve }
        write { writeText("Echo: $line") }
    }
}.orReturn { return Outcome.failed(it) }
```

## Long-lived servers

Bound on an owner, the server and the connections it accepts end with the owner. `stopAccepting()` stops new
connections and leaves the existing ones running; the owner's `shutdown(how)` ends them all, gracefully (a FIN, and
`close_notify` under TLS) or immediately (a reset). A handler that throws is `OnThrow.Cut` by default: its connection is reset.
`serve(group, onDrain)` picks another owner per connection (by default the one that bound the server; `owner.group(onThrow = ...)` makes a group with another `OnThrow`, which then rules a handler's throw), and what a drain runs before the end. A throw out of `onDrain` is told to the observer as `ScopeDrainThrew` and changes nothing else: the connection's goodbye follows either way.

```kotlin
suspend fun ConnectionScope.run(scope: CoroutineScope): Outcome<Unit, Failure> {
    val backlog =
        when (val made = Backlog.AtMost.of(128)) {
            is Backlog.AtMost.Made.Ok -> made.backlog
            is Backlog.AtMost.Made.BelowOne -> Backlog.OsDefault
        }
    val server = bindTcp(BindTo.anyAddress(Port(8080)), ServerTls.Plaintext, backlog = backlog).orReturn { return Outcome.failed(it) }
    val serving = scope.launch { server.serve { readEach { write(this) } } }
    println("listening on ${server.port}")
    // ...
    serving.cancel()
    server.stopAccepting() // stops accepting new connections; the ones it has go on
    return Outcome.Ok
}
```

`BindTo.Ephemeral` takes a free port; `server.port` is the one the system picked.

## TLS

`tls` takes the certificate, and every accepted connection is encrypted before its handler sees it:

```kotlin given="chain: ReadBuffer, key: ReadBuffer"
val tls = TlsServerConfig.of(TlsIdentity.pem(chain, key))
bindTcp(BindTo.anyAddress(Port(7443)), tls) {
    serve { readEach { write(this) } }
}.orReturn { return Outcome.failed(it) }
```

A certificate or a key that cannot be used refuses the bind: `NotBound.BadSetup.TlsSetup` with `TransportFailure.Tls.IdentityUnusable`. More in [TLS](./tls).

## Time limits

A read and a write of a handler wait as long as the peer needs: there is no limit by default. The `config` of the bind sets one for every connection it accepts, and
one that passes answers `DeadlinePassed`:

```kotlin
val config = TransportConfig.Default.withReadPolicy(Deadline.Within(30.seconds)).withWritePolicy(Deadline.Within(30.seconds))
bindTcp(BindTo.anyAddress(Port(7000)), ServerTls.Plaintext, config = config) {
    serve { readEach { write(this) } }
}.orReturn { return Outcome.failed(it) }
```

## Threads

Each connection has a coroutine of its own, started where `serve` was called and with its dispatcher. Two handlers may run at the same time on two threads, so guard what
they share. A handler that waits holds no thread, and one that blocks a thread takes it from the others.

## Who hears of a failure

- **The bind** answers it: `NotBound`.
- **One connection**: its reads and writes answer it, as on a client.
- **What a handler throws** goes to nobody but the observer: the connection ends, and `ConnectionEnded` carries `End.Threw` with the exception. Without an observer
  nothing is printed, so a server should have one.
- **An accept that the system refused** (no descriptor, no memory) is told to the observer as `AcceptFailed`. The server waits a moment and goes on.
- **A TLS handshake that failed** ends that client only; its handler never runs.

```kotlin
import com.ditchoom.sansio.AllLayers

val config = TransportConfig.Default.observe(AllLayers.Warning) { fact -> println(fact) }
```

## Clients that have not finished the TLS handshake

A TLS listener shakes hands with at most 1,024 clients at a time, each for at most the connect limit of the config. When every place is taken, the next
client still gets one: the client that connected first and has sent nothing makes room for it. An address with more than an eighth of the places gives up its
own before those of another address are touched. An IPv6 address counts by its first 64 bits. The observer hears `HandshakesTurnedAway` with how many were
turned away: at the 1st, 2nd, 4th, 8th and so on, and the rest once there is room again. On Apple the system does not say who is silent, so there
only the share of each address holds.

## Echo Server

An echo server that sends back every read as it arrives:

```kotlin
bindTcp(BindTo.anyAddress(Port(9000)), ServerTls.Plaintext) {
    serve {
        readEach { write(this) }               // the bytes are lent: sent in place, never copied
    }
}.orReturn { return Outcome.failed(it) }
```
