---
sidebar_position: 2
title: "Sending: write, queue and flush"
---

# Sending: `write`, `queue` and `flush`

Every stream of bytes sends with the same three words: a TCP connection with or without TLS, a tunnel, a QUIC stream, a WebTransport stream. A file does too, through `writer()` and `appender()`.
They differ in one thing: what "ok" says.

| Call | "ok" says | Use it for |
|---|---|---|
| `write(…)`, in every form | the system has the message, and all that was queued before it | a message whose answer you need |
| `queue(value, codec)` | the message is in our queue | many small messages |
| `flush()` | the system has all that was queued | the end of a batch |

```kotlin given="socket: TcpConnection"
// One message: ok when the system has it.
socket.write(Ping(1), PingCodec).orReturn { return Outcome.failed(it) }

// Many small ones: each is ok when our queue has it, and they leave together.
for (n in 2..1000) socket.queue(Ping(n), PingCodec).orReturn { return Outcome.failed(it) }
socket.flush().orReturn { return Outcome.failed(it) }
```

If the server has cut the connection, the `write` above says so. The first `queue` may still answer "ok". Then the next call says it, at the
latest `flush()`. If you make no next call, nobody tells you.

## When a queued message leaves

You do not have to call `flush()` for the bytes to leave. A queued message never stays behind:

- when your coroutine's dispatcher has run what it had to do, all that was queued since leaves in one call to the system;
- when the first 16 KiB of such a turn are full, they leave at once;
- a caller without a later turn (`Dispatchers.Unconfined`) sends at once;
- a `write`, a `flush()`, a `closeWrite()` and a `close(within)` send it before they do their own work.

There is no timer. `flush()` is there to know that it left, and to have it leave now.

`queue` waits only when 256 KiB are waiting to leave, until 64 KiB are left. So a slow receiver slows your sender instead of filling memory. A
message larger than 16 KiB is not queued: `queue` then returns when the system has it, like `write`.

## Order

One coroutine's messages arrive in the order of its calls, whichever of the three it uses. Calls from several coroutines are safe: each message
stays whole. Whose comes first is only fixed when one call returned before the other began.

`flush()` and `write` wait until the queue is empty, so also for what other coroutines queue in the meantime.

## What happens to a queued message

| What you do, or what happens | The queued message |
|---|---|
| `closeWrite()`, or `close(within)` | leaves first, then our end follows. `closeWrite()` answers a `CloseWriteFailed` if it could not. `close(within)` waits, up to `within`, until it is delivered, and reports what was not; `abort()` drops what is unsent. |
| `abort()`, or a reset of the stream | is dropped |
| the connection dies | is dropped, and your next `queue`, `write` or `flush()` answers why |
| the coroutine that queued it is cancelled | leaves all the same. Only a `queue` that was still waiting for room has queued nothing. |
| the bound of a `flush()` passes | stays queued and leaves later. Only the wait ends. |

After a failed send every later call answers that failure. A `write` never goes out behind a message that was lost.

## What "the system has it" means

It does not mean that the other side has read the message, or has got it. Only an answer from the other side tells you that. What it does mean
depends on what carries the stream:

| Stream | "ok" of `write` and `flush()` |
|---|---|
| TCP, TLS | the operating system took the bytes into its send buffer |
| TCP, TLS on Apple | Network.framework has copied them. It may send them later, and a failure it meets then comes with your next call. |
| a tunnel over HTTP/2 | the other side's windows let the bytes go, and the connection under it wrote them |
| a QUIC stream, WebTransport and HTTP/3 over it | the QUIC connection has them in its own send queue, inside your process. It sends them and repeats what is lost, without another call from you. |
| WebTransport in a browser | the browser took them |
| a file | the system has the bytes. They need not be on the disk yet: see [Files](#files). |

A QUIC stream and a file have no queue of ours in front. There `queue` does what `write` does, and `flush()` has nothing to do.

## Files

`writer()` and `appender()` give you a file as a stream. Each `write` and each `queue` is in the file, in order, when it answers. If the app
crashes after that, nothing is lost.

Neither `write` nor `flush()` puts anything safely on the disk. If the power fails, bytes the system had not stored yet may be lost. To be sure, call
`sync` on the scope, and say how sure:

```kotlin top
import com.ditchoom.file.Durability
import com.ditchoom.file.FileSystem
import com.ditchoom.file.append
import com.ditchoom.file.appender
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.ExperimentalIoApi

@OptIn(ExperimentalIoApi::class)
suspend fun keep(files: FileSystem, log: FilePath): Outcome<Durability, Failure> =
    files.append(log) {
        val out = appender()
        out.write(Ping(1), PingCodec).orReturn { return@append Outcome.failed(it) }
        out.write(Ping(2), PingCodec).orReturn { return@append Outcome.failed(it) }
        sync(Durability.OnDisk) // now both survive a power loss
    }
```

`queue` saves nothing on a file: each value is a write of its own. For many small ones, build one buffer with `write { … }`.

## Memory

`queue` and `write(value, …)` take care of the memory: you free nothing. See [Memory: who owns a buffer](./memory-ownership).
