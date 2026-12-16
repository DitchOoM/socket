---
sidebar_position: 1
title: Slow consumers
---

# Slow consumers

A response's content arrives in pieces the connection keeps without copying. Until a piece is released, the
connection counts it as held: on HTTP/1.1 against the link's held bound (`TransportConfig.withHeldBytes`, 64 MiB by
default; once full, the socket is not read and TCP slows the server), on HTTP/2 against the stream's flow-control window (the credit goes back only on release, so the
server stops at the window for that stream alone). How fast your code lets go of pieces is how fast the server may
send. There are two ways to consume a response.

## Decode, then release: `receive(codec)`

A method returning `Outcome<T>` gathers the content, decodes it, and releases every piece before it
returns. Memory per call is bounded by `HttpSettings.maxContentBytes`; a slow step after the call holds nothing of
the connection's.

```kotlin
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.api.GET
import com.ditchoom.http.api.Path

class Item(val id: Long)

@OptIn(ExperimentalHttpApi::class)
interface ItemApi {
    @GET("items/{id}")
    suspend fun item(@Path id: Long): Outcome<Item>
}
```

```kotlin given="api: ItemApi"
val item = api.item(7).orReturn { return Outcome.failed(it) } // decoded; the connection is free again
println(item.id)       // as slow as it likes
```

Scale it with concurrency, not with buffering: the most calls in flight is the most memory held.

- `PoolLimits.maxConnections` (HTTP/1.1 client): connections per origin, one exchange each.
- `H2Settings.maxConcurrentStreams` (HTTP/2): streams per connection.
- `H1ServerSettings.maxInFlight` (HTTP/1.1 server): requests read ahead of their handlers.

## Stream and hold: `receiveEach`

A method that takes a `FlowCollector<ReadBuffer>` and returns `Outcome<Unit>` hands each piece to your
handler as it arrives. A piece is valid only inside the handler and is released when the handler returns (or throws,
or the call is cancelled). A handler that suspends is the backpressure, as with `Flow.collect`.

```kotlin
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.api.GET
import com.ditchoom.http.api.Query

@OptIn(ExperimentalHttpApi::class)
interface ExportApi {
    @GET("export")
    suspend fun export(@Query since: Long, each: FlowCollector<ReadBuffer>): Outcome<Unit>
}
```

```kotlin given="api: ExportApi, since: Long"
api.export(since) { chunk -> process(chunk) } // copy out of `chunk` what you keep
    .orReturn { return Outcome.failed(it) }
```

Memory per call is the stream's window (HTTP/2, `H2Settings.streamWindow`) or the link's held bound (HTTP/1.1), never
the size of the content. The answer is `Ok` once the content was read whole and `Interrupted` (phase `ResponseBody`)
when it was cut. What the handler throws is rethrown unchanged, as from `Flow.collect`: every piece is released and a
connection with content left unread is ended. A streamed call is not sent again by `retry` once a piece
may have reached the handler. On a main thread the handler runs on `HttpSettings.dispatcher`.

Pick decode-then-release when the value fits in memory and the slow work comes after; pick stream-and-hold when the
content is large or unbounded and each piece can be handled on its own.
