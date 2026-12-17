---
sidebar_position: 2
title: TCP Listener
---

# TCP Listener

`TcpListener.bind(port)` listens for inbound TCP connections and answers an `Outcome`: the `BoundServer`, or
`NotBound(port, why)`. Its block form unbinds when the block returns; `serve { }` runs a handler per accepted
connection, with the connection as its receiver, and a handler that throws ends only its own connection.

```kotlin
TcpListener.bind(7000) {
    serve {                                    // this: TcpConnection, one per accepted connection
        val line = read { readString() }.orReturn { return@serve }
        write { writeText("Echo: $line") }
    }
}.orReturn { return Outcome.failed(it) }
```

## Long-lived servers

Without a block, `bind` answers the `BoundServer` for you to close:

```kotlin
suspend fun run(scope: CoroutineScope): Outcome<Unit> {
    val server = TcpListener.bind(8080, backlog = 128).orReturn { return Outcome.failed(it) }
    val serving = scope.launch { server.serve { readEach { write(this) } } }
    println("listening on ${server.port}")
    // ...
    serving.cancel()
    server.close() // stops accepting new connections
    return Outcome.Ok
}
```

`port = 0` asks the OS for a free port; `server.port` is the one it picked.

## Echo Server

An echo server that sends back every read as it arrives:

```kotlin
TcpListener.bind(9000) {
    serve {
        readEach { write(this) }               // the bytes are lent: sent in place, never copied
    }
}.orReturn { return Outcome.failed(it) }
```
