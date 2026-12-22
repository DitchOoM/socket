---
sidebar_position: 2
title: Transfer progress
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
