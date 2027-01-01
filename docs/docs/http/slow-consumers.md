---
sidebar_position: 1
title: Slow consumers
---

# Slow consumers

A response's content arrives in pieces the connection keeps without copying (on HTTP/3 with one copy). Until a piece is released, the
connection counts it as held: on HTTP/1.1 against the client's held bound (`HttpSettings.withHeldBytes`, 1 MiB by
default; once full, the socket is not read and TCP slows the server), on HTTP/2 and HTTP/3 against the stream's flow-control window (the credit goes back only on release, so the
server stops at the window for that stream alone). How fast your code lets go of pieces is how fast the server may
send. There are two ways to consume a response.

## Decode, then release: `receive(codec)`

A method returning `Outcome<T, Failure>` gathers the content, decodes it, and releases every piece before it
returns. Memory per call is bounded by `HttpSettings.maxContentBytes`; a slow step after the call holds nothing of
the connection's.

```kotlin
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.api.Get
import com.ditchoom.http.api.Path
import kotlinx.serialization.Serializable

@Serializable
class Item(val id: Long)

@OptIn(ExperimentalHttpApi::class)
interface ItemApi {
    @Get("items/{id}")
    suspend fun item(@Path id: Long): Outcome<Item, Failure>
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
- `ServerLimits.unreadBody` (every server): what waits of one body that its handler does not read, [1 MiB by default](server.md#options).

## Stream and hold: a block that reads in place

A method that takes a `read: suspend HttpResponse.() -> T` block and returns `HttpResult<T>` lends the answer to your block, on a
2xx only: any other answer is its own case of the result and the block does not run. The block reads the content in place as it
comes (`body.readEach { }`), and sees `head`, `chain`, `download` and `trailers()`. A piece is valid only inside the block that
reads it. A block that suspends is the backpressure, as with `Flow.collect`.

```kotlin
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.api.Get
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.api.Query
import com.ditchoom.http.client.HttpResponse

@OptIn(ExperimentalHttpApi::class)
interface ExportApi {
    @Get("export")
    suspend fun <T> export(@Query since: Long, read: suspend HttpResponse.() -> T): HttpResult<T>
}
```

```kotlin given="api: ExportApi, since: Long"
val done = api.export(since) { body.readEach { process(readString()) } } // copy out of a piece what you keep
```

Memory per call is the stream's window (HTTP/2, `H2Settings.streamWindow`; HTTP/3, `FlowControl.initialMaxStreamDataBidiLocal`) or the link's held bound (HTTP/1.1), never
the size of the content. However the block is left (its value, a throw, a cancel, a `return` from the function around
the call) the connection goes back: used again when the content was read to its end, or nearly, and ended otherwise.
What the block throws is rethrown unchanged. A call that streams is not sent again by `retry` once a piece may have
reached the block. The block runs where you call from: one that writes a file belongs on a dispatcher for that (`withContext(Dispatchers.IO) { api.export(...) }`).

Pick decode-then-release when the value fits in memory and the slow work comes after; pick stream-and-hold when the
content is large or unbounded and each piece can be handled on its own.
