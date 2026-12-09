---
sidebar_position: 2
title: Server Socket
---

# Server Socket

`ServerSocket.bind(port)` listens for inbound TCP connections and answers an `Outcome`: the `BoundServer`, or
`NotBound(port, why)`. Its block form unbinds when the block returns; `serve { }` runs a handler per accepted
connection, with the connection as its receiver, and a handler that throws ends only its own connection.

```kotlin
ServerSocket.bind(7000) {
    serve { writeString("Echo: ${readString()}") }
}.orReturn { return it }
```

## Long-lived servers

Without a block, `bind` answers the `BoundServer` for you to close:

```kotlin
val server = ServerSocket.bind(8080, backlog = 128).orReturn { return it }
val serving = launch { server.serve { writeString("Echo: ${readString()}") } }
println("listening on ${server.port}")
// ...
serving.cancel()
server.close() // stops accepting new connections
```

`port = 0` asks the OS for a free port; `server.port` is the one it picked.

## Streaming Echo Server

An echo server that streams lines back to each client:

```kotlin
ServerSocket.bind(9000) {
    serve {
        readFlowLines().collect { line -> writeString("Echo: $line\n") }
    }
}.orReturn { return it }
```
