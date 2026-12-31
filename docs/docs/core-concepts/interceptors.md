---
sidebar_position: 7
title: Interceptors
---

# Interceptors

An interceptor wraps one dial, one stream open, one session open or one request, and decides whether, when and how often the rest of the chain runs, and what the call answers. It runs in the caller's coroutine, once per call. It never sees a packet or a chunk.

One `TransportConfig.withInterceptor` call puts it on every entry point that config makes:

| What it wraps | Where |
|---|---|
| a dial | `TcpConnection.connect`, `TcpConnection.transport` (TCP and TLS), `connectQuic` |
| a stream open | `QuicConnection.openStream`, `openSendStream` and their block forms |
| a session open | `connectWebTransport` over HTTP/3, on a connection of its own or on one the app holds |
| a request | `Http3Connection.request` (both forms) |

HTTP/1.1 and HTTP/2 requests share one call path in `Http`, where `http.intercept(…)` has always put an interceptor on every call of that client. The same interceptors work there.

```kotlin
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.call.RetryPolicy
import com.ditchoom.sansio.call.retry

@OptIn(ExperimentalSansIoApi::class)
suspend fun dialWithRetry(host: String, port: Int): Outcome<Unit, Failure> {
    // Each interceptor added goes outside the ones before it. Retry waits on the config's monotonic clock, three tries in all by default.
    val base = TransportConfig.Default
    val config = base.withInterceptor(retry(RetryPolicy.Default, base.clock))
    return connectTcp(Dial(host, port), TlsConfig.Default, config = config) { println("connected to $host") }
}
```

`retry` repeats a call only when the failure says nothing reached the peer that acted on it: a refused or timed-out dial, a QUIC stream open that waited out its deadline at the peer's limit, a request that never left. A certificate the check refused, a platform setting that withholds access, or a connection that ended are never repeated. A request that was sent is repeated only if it is replay-safe (GET, HEAD, OPTIONS, or any call with an `Idempotency-Key`).

## Writing one

```kotlin
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.call.Attempt
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Interceptor
import kotlin.time.TimeSource

@OptIn(ExperimentalSansIoApi::class)
class Timing : Interceptor {
    override suspend fun <R> intercept(call: CallInfo, attempt: Attempt<R>): CallResult<R> {
        val started = TimeSource.Monotonic.markNow()
        val result = attempt.run()          // the rest of the chain, once; call it again to repeat the call
        println("$call took ${started.elapsedNow()}")
        return result
    }
}
```

An interceptor may answer without running the rest, with a `CallResult.failed(...)` of its own. The call then answers that failure: a dial's `Outcome` fails with it, a stream open answers `StreamNotOpened.Intercepted`, a request throws `Http3TransportException` holding `Http3TransportFailure.Intercepted`, and `connectWebTransport` fails with it, as a dial does. A failure the call itself made reaches the caller exactly as it was.

## What it costs

With no interceptor (the default) nothing is built and nothing suspends: a connect, a stream open or a request costs the same bytes as before. With one, the cost is on the dial, the open or the request only: one `CallInfo`, one attempt object per interceptor, and a coroutine frame for an interceptor with work after `attempt.run()`.

## What shows in the observer

Each attempt of a repeated dial is a whole dial: it tells its own `ConnectFailed` or `Connected` to the observer of the config (`observe(…)`). A request an interceptor sends twice tells two `RequestStarted`. HTTP/3's own streams (control, QPACK) and the streams inside a WebTransport session run through no interceptor.
