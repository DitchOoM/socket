---
sidebar_position: 2
title: Transfer progress and call states
---

# Transfer progress

An upload or a download has a `TransferProgress`: plain counters the connection's loop writes and any thread may read, at any time, without a lock and without anything being allocated per read.

| Read | Means |
|---|---|
| `sent` | bytes that went into the output handed to the link (on TCP this can run ahead of the network by the operating system's buffer); a piece HTTP/2 holds for window credit is still queued, so it is in `pending`, not `sent` |
| `acked` | `Acked.Bytes` where the protocol reports acknowledgements (QUIC, HTTP/3), else `Acked.NotTracked` |
| `received` | bytes of a download that arrived |
| `total` | `TransferTotal.Known(bytes)` when a Content-Length said so, else `TransferTotal.Unknown` (a chunked body is unknown; a compressed body counts the compressed bytes) |
| `pending` | `total` less the bytes moved; `Unknown` while `total` is |
| `state` | `Moving`, then `Over(end)`; the counters are final once it is over |

## Polling for a progress bar

Read the counters on your own schedule, and read them once more after the transfer is over: that last read is the final value.

```kotlin
import com.ditchoom.sansio.TransferProgress
import com.ditchoom.sansio.TransferState
import com.ditchoom.sansio.TransferTotal

suspend fun showBar(progress: TransferProgress) {
    while (progress.state is TransferState.Moving) {
        val done = progress.received.inWholeBytes
        when (val total = progress.total) {
            is TransferTotal.Known -> println("$done of ${total.bytes.inWholeBytes} bytes")
            TransferTotal.Unknown -> println("$done bytes")
        }
        delay(100.milliseconds)
    }
    // The transfer is over: one more read is the last value.
    println("finished with ${progress.received.inWholeBytes} bytes, ${progress.state}")
}
```

## Being told

`onChange` sets one callback for the transfer. It runs on the connection's thread at the end of each loop pass in which this transfer moved (not every tick), and once more when the transfer is over, with `state` `Over`. It does not suspend and must be quick: hand the numbers on and return. A throw ends the callback (`progress.callback` says `Threw`), never the transfer. `onChange` answers `Subscribed.Live` (the callback will get the end) or `Subscribed.TooLate` (the transfer was over first: it is never called, so read the counters); never both, never neither. A transfer with no callback pays one check per pass and allocates nothing.

```kotlin
import com.ditchoom.sansio.Subscribed
import com.ditchoom.sansio.TransferProgress

fun follow(progress: TransferProgress, bar: (Long) -> Unit): Subscribed =
    progress.onChange { p -> bar(p.received.inWholeBytes) }
```

We give no `Flow`. To have one, build it on `onChange`:

```kotlin
import com.ditchoom.sansio.TransferProgress

fun TransferProgress.bytes(): Flow<Long> =
    callbackFlow {
        onChange { p -> trySend(p.received.inWholeBytes) }.let { }
        awaitClose { }
    }.conflate()
```

## What a call is doing

An HTTP call is queued, in flight or ended. `CallTracking.onState` tells you which, before the first byte moves:

```kotlin
import com.ditchoom.http.client.CallState

fun wordFor(state: CallState): String =
    when (state) {
        is CallState.Queued -> "Queued"
        is CallState.InFlight -> "Loading"
        is CallState.Ended -> "Done"
    }
```

These three are closed for good. Under them you can look as closely as you like. This is a list of photos that load, each row on its own call:

```kotlin
import com.ditchoom.http.Method
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.CallProgress
import com.ditchoom.http.client.CallState
import com.ditchoom.http.client.CallTracking
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpRequest
import com.ditchoom.http.client.get
import com.ditchoom.sansio.TransferTotal

fun labelOf(call: CallProgress, state: CallState): String =
    when (state) {
        is CallState.Queued -> "Queued"
        is CallState.InFlight.Connecting -> "Connecting"
        is CallState.InFlight.Uploading -> "Sending"
        is CallState.InFlight.AwaitingResponse -> "Waiting for the server"
        is CallState.InFlight.Downloading -> percentOf(call)
        is CallState.Ended.Completed -> "Done"
        is CallState.Ended.Failed -> "Failed"
        is CallState.Ended.Cancelled -> "Cancelled"
        is CallState.Ended.Threw -> "Our own mistake"
    }

fun percentOf(call: CallProgress): String {
    val got = call.download.received.inWholeBytes
    return when (val total = call.download.total) {
        is TransferTotal.Known -> "${got * 100 / maxOf(1, total.bytes.inWholeBytes)} %"
        TransferTotal.Unknown -> "$got bytes"
    }
}

suspend fun loadPhoto(http: HttpClient, photo: Url, show: (String) -> Unit): HttpResult<String> {
    val track =
        CallTracking.Default
            .onState { call, state -> show(labelOf(call, state)) }
            .onDownload { p -> show("${p.received.inWholeBytes} bytes") }
    return http.get(photo, Bodies.Text, track)
}
```

| State | The call |
|---|---|
| `Queued.ForApp` | is with your own code: a step runs, its content is encoded, or an interceptor has it (see [below](#calls-through-an-origin-and-generated-apis)) |
| `Queued.ForConnection` | waits because every connection to that server is busy, or because the one there is has been silent and must first answer |
| `Queued.ForStream` | has its connection and waits until the server allows one more request (HTTP/2 and HTTP/3). Every such call passes here, mostly for far less than a millisecond |
| `InFlight.Connecting.Dialing` | waits for the name lookup, the dial and the TLS handshake. The server has nothing of it yet |
| `InFlight.Uploading.Content` | sends its content; no answer yet. A request without content skips this |
| `InFlight.AwaitingResponse.Head` | is sent, and the server has not answered |
| `InFlight.Downloading.WhileUploading` | is being answered while its content still goes out |
| `InFlight.Downloading.Content` | is being answered; also while you read an answer that has arrived |
| `Ended.Completed(status)` | has an answer, whatever its status: a 404 too, and also when your block left some of it unread |
| `Ended.Failed(why)` | has no usable answer |
| `Ended.Cancelled` | was cancelled, by a `withTimeout` too |
| `Ended.Threw(error)` | ended because your own code threw: the block that reads or writes, an interceptor, a step or an encoder |

Match with `is`: a later version may add finer cases under `Queued`, `Ended` and the four of `InFlight`.

The callback gets the `CallProgress` of the call from the first state on, before anything is sent. Keep it and read it whenever you like, from any thread:

| Read | Means |
|---|---|
| `state` | the state now |
| `stateSince` | when the call came into that state, counted from its beginning |
| `elapsed` | how long the call has run, or ran |
| `attempts` | how often the request was given to a connection: 2 after a redirect, or when the client or an interceptor sent it again. A dial that failed is none |
| `connection` | `None`, `New(version)` when the call waited for the connection to be made, `Reused(version)` when it was there |
| `upload`, `download` | the counters above |
| `callback` | whether your callback threw, and so is not called any more |

- After a redirect, or when the request is sent again, the state goes back to queued or connecting. It never leaves `Ended`.
- Each read is of its own moment: between `call.state` and `call.attempts` the call may have gone on.
- **Threads.** The callback runs on the thread that made the change: the connection's for what the server does, your call's for queued, connecting and the end, and for a
  cancel the thread that cancels. So it is safe to start a call on Android's main thread, but `show` above must hand its text to the main thread before it touches a view
  (`mainScope.launch { ... }`, `view.post { ... }`). Be quick: while the callback runs, the other calls on that connection wait.
- It never runs twice at a time. If the state changes while it runs, it is called again with the newest state. The last call is the one with `Ended`; it can come just after the call returned.
- When a request is sent again, its bytes count again, in `total` too: a bar goes back a little, and never passes 100 %.
- How many calls wait before yours is not told: over HTTP/3 the client does not know it.
- A call that nobody follows pays nothing for this.

We give no `Flow` here either:

```kotlin
import com.ditchoom.http.client.CallState
import com.ditchoom.http.client.CallTracking

fun statesOf(run: suspend (CallTracking) -> Unit): Flow<CallState> =
    callbackFlow {
        // The end closes the flow, not the return of the call: it can be told a moment after that.
        run(
            CallTracking.Default.onState { _, state ->
                trySend(state)
                if (state is CallState.Ended) close()
            },
        )
        awaitClose { }
    }.conflate()
```

## Calls through an origin, and generated APIs

The short calls of the client (`get`, `post`, `put`, `patch`, `delete`, `head`) take the `CallTracking` as their last value before the block, as `send` does. So do the calls of `http.at(origin)`:

```kotlin given="http: HttpClient, track: CallTracking"
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.CallTracking
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.get

val photos = http.at(Origin.Https("photos.example.com"))
println(photos.get(RequestTarget("/42"), Bodies.Text, track))
```

A method of a [generated API](./generated-apis.md#following-a-call) takes one as a parameter. An origin can have interceptors, and this is what you see of them:

| The interceptor | You see |
|---|---|
| passes the call on | nothing of it |
| answers by itself, from a cache | `Queued.ForApp`, then `Ended.Completed` with the status it names; `attempts` is 0 and `connection` is `None` |
| tries again after a failure | `Queued.ForApp` from the failure on, also while it waits, then the next try; `attempts` goes up. The call ends once |
| answers from a cache after a failure | `Queued.ForApp`, then `Ended.Completed`; `attempts` and `connection` say what was tried |
| gives up a try after a time of its own | the next try; what the server still says to the first is not told |
| throws | `Ended.Threw` |

A failed answer that no interceptor replaces passes `Queued.ForApp` for a moment too, before `Ended`: until its interceptors return nobody knows that they will not try again.
