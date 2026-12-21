---
sidebar_position: 2
title: TCP Listener
---

# TCP Listener

`bindTcp(BindTo.anyAddress(port))` listens for inbound TCP connections and answers an `Outcome`: the `TcpListener`, or
`NotBound(port, why)`. Its block form unbinds when the block returns; `serve { }` runs a handler per accepted
connection, with the connection as its receiver, and a handler that throws ends only its own connection.

```kotlin
bindTcp(BindTo.anyAddress(Port(7000))) {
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
suspend fun ConnectionScope.run(scope: CoroutineScope): Outcome<Unit> {
    val backlog =
        when (val made = Backlog.AtMost.of(128)) {
            is Backlog.AtMost.Made.Ok -> made.backlog
            is Backlog.AtMost.Made.BelowOne -> Backlog.OsDefault
        }
    val server = bindTcp(BindTo.anyAddress(Port(8080)), backlog = backlog).orReturn { return Outcome.failed(it) }
    val serving = scope.launch { server.serve { readEach { write(this) } } }
    println("listening on ${server.port}")
    // ...
    serving.cancel()
    server.stopAccepting() // stops accepting new connections; the ones it has go on
    return Outcome.Ok
}
```

`port = 0` asks the OS for a free port; `server.port` is the one it picked.

## Echo Server

An echo server that sends back every read as it arrives:

```kotlin
bindTcp(BindTo.anyAddress(Port(9000))) {
    serve {
        readEach { write(this) }               // the bytes are lent: sent in place, never copied
    }
}.orReturn { return Outcome.failed(it) }
```
