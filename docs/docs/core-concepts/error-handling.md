---
sidebar_position: 5
title: Error Handling
---

# Error Handling

A connect, a read, a write, a request and a file call answer a result: the value, or the `Failure` that says why there is none. Nothing a
network does is thrown at you.

Read a failure from the top down:

1. **the result**, where doing something twice does harm: did it happen, or may it have? ([The payment](#the-payment-ask-the-result-first))
2. **`failure.kind`**: what to do, and what to say. Eleven kinds for every module, TCP to HTTP to files.
3. **the exact failure**, in the few places that need its fields: `Connect.Refused`, `End.Violated`, `Declined`'s status.

## What to tell the user: the kind

A photo app shows one line for whatever went wrong. This is all of it, for every failure of every module:

```kotlin top
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.UserAction

// What a person must change, in your words. `UserAction` is an open set (a later release names more), so this `when` has an `else`.
fun pleaseChange(action: UserAction): String =
    when (action) {
        UserAction.AllowLocalNetwork -> "Allow this app to reach devices on your network"
        UserAction.AllowCellular -> "Allow this app to use mobile data"
        UserAction.AllowWifi -> "Allow this app to use Wi-Fi"
        UserAction.SignInToNetwork -> "Sign in to this network"
        UserAction.FreeSpace -> "Free some space on this device"
        UserAction.ChangeSystemPolicy -> "A policy of this device or network stands in the way"
        else -> "Change a setting of this device"
    }

fun textFor(kind: FailureKind): String =
    when (kind) {
        is FailureKind.Offline -> "You are offline"
        is FailureKind.NoConnection -> "Cannot reach the server"
        is FailureKind.TooSlow -> "This takes too long"
        is FailureKind.Busy -> "Busy. Try again soon"
        is FailureKind.NotSecure -> "This network is not safe, or wants you to sign in"
        is FailureKind.NeedsUser -> pleaseChange(kind.action)
        is FailureKind.Declined.LoginNeeded -> "Please log in again"
        is FailureKind.Declined -> "Not available"
        is FailureKind.PeerBroken -> "The server has a problem"
        is FailureKind.Stopped -> ""
        is FailureKind.WrongCall, is FailureKind.Unexpected -> "Something went wrong in the app"
    }
```

There is no `else`, and none is needed later: the eleven are closed for good. What a later release adds is a finer case under one of them, as
`LoginNeeded` is one under `Declined`, or a value such as a `UserAction`.

**Every kind is a type, so ask with `is`.** An app built today keeps working with a later release: a finer case of `NoConnection` still is a
`NoConnection`. Two rules follow, and the compiler holds you to both:

- `kind == FailureKind.NoConnection` does not compile.
- If you list finer cases, name the kind they are under too, after them: `is LoginNeeded`, then `is Declined`.

**The order counts.** `is Declined.LoginNeeded` must stand before `is Declined`. The other way round it compiles without a warning, and nobody is
ever asked to log in.

**An `End` has a kind too, and it can surprise.** `readEach` answers how the link ended. A server that finished in order is `End.PeerFinished`,
and its kind is `NoConnection`: an app that shows only the kind says "Cannot reach the server" after a perfect download. Ask for `End.PeerFinished`
before you ask for the kind.

Who makes a failure takes the value in small letters: `FailureKind.noConnection`, `FailureKind.busy(wait)`. Use it to give a kind, never to
compare with one.

Ask a result or a failure for its kind and show it:

```kotlin top
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.api.Unsuccessful
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.get

suspend fun caption(http: HttpClient, photo: String): String =
    when (val answer = http.get("https://api.example.com/photos/$photo/caption", Bodies.Text)) {
        is HttpResult.Success -> answer.value
        is Unsuccessful -> textFor(answer.kind)
    }
```

`kind.retry` says whether trying again can help. It never says that doing it twice is harmless: [the result](#the-payment-ask-the-result-first) does.

| Kind | When | `kind.retry` |
|---|---|---|
| `Offline` | the device itself says that it has no network | `WhenNetworkChanges` |
| `NoConnection` | no connection, or it is gone: refused, no such host, no answer to the connect, a lost link | `Soon` |
| `TooSlow` | connected, and the answer did not come in time | `Soon` |
| `Busy(wait)` | something is full, there or here: 429, 503, all connections in use | `After(time)` if a time was told, else `Soon` |
| `NotSecure` | nobody proved who answers: a wrong certificate, or the login page of a hotel's network | `WhenNetworkChanges` |
| `NeedsUser(action)` | a person must change what `action` names: `AllowLocalNetwork`, `AllowCellular`, `SignInToNetwork`, `FreeSpace`, ... | `AfterUser` |
| `Declined` | somebody who may decide said no: 404, "file not found", no protocol in common | `NotAsIs` |
| `Declined.LoginNeeded` | the same, and a login helps: 401, a client certificate that the server refused | `NotAsIs` |
| `PeerBroken` | the other side broke its protocol, or answered 500 | `NotAsIs` |
| `WrongCall` | the call cannot work as it was made: no URL, larger than your own limit | `NotAsIs` |
| `Stopped` | this side ended it: closed, cancelled. Show nothing | `NotAsIs` |
| `Unexpected` | a bug, or an error that nobody has named yet. Report it | `NotAsIs` |

`Busy` never makes up a time: `wait` is `Wait.AtLeast(time)` when the server sent `Retry-After`, and `Wait.Unstated` when nobody told one:
wait then as after a lost connection, a little longer each time.

## Groups are closed, details may grow

Every answer of this library is a sealed tree, from coarse to fine: `QuicConnectionEnd.Network.Gone.NoPathLeft` is a detail of the group
`Network.Gone`, which is in the group `Network`.

- **Groups are closed for good.** No version adds, removes or renames one.
- **A new detail under a group may come in any version**, and the release notes name it. It has the group's meaning, so code that matches the
  group is right about it already.

What that means for a `when`:

- **An app** may name every detail and leave out the `else`. It is compiled again when it takes a new version, and the compiler shows the
  place that a new detail needs.
- **A library** matches groups, or keeps an `else`. It is not compiled again with the app that uses it, so a detail it has never seen can
  reach it, and a `when` without a branch for it throws.

```kotlin given="end: QuicConnectionEnd"
val lost =
    when (end) {
        is QuicConnectionEnd.TimedOut.Idle -> true    // one detail that matters here
        is QuicConnectionEnd.Network -> true          // a group: what is added to it later is in it
        else -> false
    }
```

## The payment: ask the result first

:::warning
**The kind alone must not decide to send again.** Two failures of one kind can be a request that never left and one that the server
carried out.
:::

A payment whose connection was refused, and one whose connection was cut while the bank worked, are both `NoConnection`, and both say
`retry` = `Soon`. Sending the second one again pays twice. What tells them apart is the **result**:

```kotlin top
import com.ditchoom.http.api.HttpResult
import com.ditchoom.outcome.Retry

sealed interface Payment {
    data object Paid : Payment
    data class SendAgain(val retry: Retry) : Payment
    data object AskTheBank : Payment
    data class Failed(val text: String) : Payment
}

fun next(result: HttpResult<Unit>): Payment =
    when (result) {
        is HttpResult.Success -> Payment.Paid
        // The server certainly did not act on it: now the kind may say when.
        is HttpResult.NotSent -> Payment.SendAgain(result.kind.retry)
        // It may have. Ask the bank for this payment before anything else.
        // A redirect too: "303 See Other" is how many servers answer an order that they took.
        is HttpResult.NoResponse, is HttpResult.Incomplete, is HttpResult.Unreadable, is HttpResult.ServerError,
        is HttpResult.Redirection,
        -> Payment.AskTheBank
        is HttpResult.ClientError -> Payment.Failed(textFor(result.kind))
    }
```

| What you did | It certainly did not happen | It may have happened |
|---|---|---|
| an HTTP request | `HttpResult.NotSent` | `NoResponse`, `Incomplete`, `Unreadable`, `ServerError`, `Redirection` |
| a message of a protocol | `NotSent` | `SentNoAck` |
| bytes at the end of a file | any other `FileFailure` | `FileFailure.AppendFailed`: `stored` bytes are in the file |

The file is the same trap. `AppendFailed` never says `Soon`, but a full disk is `NeedsUser(FreeSpace)`, and appending the whole
record again after the user made room writes its first part twice. Go on after the `stored` bytes, or cut the file back first. Nothing in this library repeats an
append by itself.

## When to try again

`kind.retry` is computed from the kind, so the two never disagree. A sync job that must get there some day, and that **may run twice** (it reads, or
the server knows each upload by an id):

```kotlin top
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Retry
import com.ditchoom.outcome.retry

enum class Job { WhenConnected, WithBackoff, WhenAppOpens, Drop }

fun jobAfter(kind: FailureKind): Job =
    when (kind.retry) {
        Retry.WhenNetworkChanges -> Job.WhenConnected
        Retry.Soon, is Retry.After -> Job.WithBackoff
        Retry.AfterUser -> Job.WhenAppOpens
        Retry.NotAsIs -> if (kind is FailureKind.Declined.LoginNeeded) Job.WhenAppOpens else Job.Drop
    }
```

## A chat that reconnects

A session with a reconnect plan (`Reconnect.Default`) dials again by itself, by the kind of what ended the link: `NoConnection`, `TooSlow`, `Offline` and
`Busy` soon, a server that is [not trusted](#a-server-that-is-not-trusted) slowly, and never after the server closed the link with a `Declined`. So **the codes of your protocol say their kind**. A code
that says nothing is `NoConnection`, and a user you banned would dial for ever:

```kotlin top
import com.ditchoom.outcome.CodeDecoder
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.WireCode
import com.ditchoom.sansio.*

enum class ChatCode(override val wire: Long, override val kind: FailureKind) : WireCode {
    Restarting(1, FailureKind.noConnection),
    TooManyUsers(2, FailureKind.busy),
    TokenTooOld(3, FailureKind.loginNeeded),
    Banned(4, FailureKind.declined),
}

val chatCodes = CodeDecoder { wire -> ChatCode.entries.firstOrNull { it.wire == wire } ?: RawCode(wire) }

@OptIn(ExperimentalSansIoApi::class)
fun banner(state: SessionState): String =
    when (state) {
        is SessionState.Live -> ""
        is SessionState.Waiting -> textFor(state.last.kind) // it dials again by itself
        is SessionState.Closed -> textFor(state.last.kind) // it does not: after LoginNeeded, log in once and open a new session
        else -> "Connecting"
    }
```

A message you sent is not the link: when its call ends in `SentNoAck`, the server may have it. Send it again only with the same id.

A failure of your own protocol has a kind too, and it does not compile without one:

```kotlin top
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor

@OptIn(ProtocolAuthor::class)
class Banned(val room: String) : Failure {
    override val kind: FailureKind get() = FailureKind.declined

    override fun toString(): String = "Failure/Banned(room=$room)"
}
```

## Exception Hierarchy

These are the exceptions a `Failure` converts to (see [After the connect](#after-the-connect)). `TransportException` carries the same failures
for code that prefers exceptions: `exception.failure` is the leaf, and it has a `kind` as every failure has.

```
sealed TransportFailure                        — one tree, coarse to fine; thrown inside the final TransportException
├── sealed Closed      — the connection is gone
│   ├── ConnectionReset, BrokenPipe, EndOfStream
│   ├── EndUnconfirmed — TLS connection ended without close_notify: data may be whole or cut short
│   ├── LinkLost       — nobody ended it: the OS gave up on a silent peer (LossKind.PeerUnanswered) or destroyed the socket (DestroyedByOs)
│   └── ClosedFault.*  — closed by this side, not connected, loop stopped, ...
├── sealed Connect     — no connection was made: Refused, NetworkUnreachable, HostUnreachable, ResetWhileConnecting,
│                        LinkLost (the OS destroyed the socket while connecting: LossKind), AccessDenied (a setting or a policy of this host: NetworkAccess), OutOfMemory, DescriptorsExhausted,
│                        OsTimedOut (the system's TCP gave up connecting), NoLocalPort (no local port to connect from),
│                        NotAllowed (the config's DialCheck refused every address: DialRefusal),
│                        NoAllowedNetwork (the config's choice of networks left none: NetworkRefusal), Unclassified
├── sealed Listen      — AddressInUse(port), AddressNotLocal, PermissionDenied(port), ChoosesNoNetwork: a bind or listen that failed, or the `from` of an `openUdp`
├── sealed UnknownHost — NoAddress, ResolveFailed
├── sealed Timeout     — Connect, CheckingAddress (the config's DialCheck did not answer in time), Handshake, Read, Write
├── sealed Resource    — OutOfMemory, DescriptorsExhausted outside a dial, NoSocket (no datagram socket, and the system did not say why)
├── sealed Tls         — TlsFault.*, NoApplicationProtocol, CertificateHashPinning, ServerCertificateRejected,
│                        ClientCertificateRejected, IdentityUnusable
└── sealed Io          — IoFault.*: CallRejected(operation, code), Unmapped(site, code) and the rest
```

```kotlin skip="the shape of the real types, shown for reading"
when (val failure = exception.failure) {
    is TransportFailure.Connect.Refused -> showNothingListening(failure.dialed)
    else -> show(textFor(failure.kind))
}
```

`exception.failureFacts()` answers `FactsOf.Ours(failure)` for any module's exception (`TransportException`, and the one of each other module that throws) and
`FactsOf.NotOurs` for anything else, a `CancellationException` included.

## Connect failures are values

A connect never throws for a network outcome. It answers an `Outcome`: the socket (or the block's value), or the
`NotOpened` why there is no connection. The block form's failure is only the dial's, and is never flattened with the block's own.

```kotlin
val tlsConfig = TlsConfig.Default
connectTcp(Dial("example.com", 443), tlsConfig) {
    write { writeText("GET / HTTP/1.1\r\nHost: example.com\r\n\r\n") }
        .fold({ read { readString() } }, { Outcome.failed(it) })
}.fold(
    { response -> println(response) },
    { why ->
        when (why) {
            is NotOpened.TurnedAway -> println("the peer turned the dial away: $why")    // port closed, reset, handshake closed by the peer
            is NotOpened.NoAnswer -> println("nobody answered: $why")                     // timed out, host unreachable
            is NotOpened.NameNotFound -> println("no address for the name: $why")
            is Untrusted -> println("certificate refused: ${why.why}")                     // PeerCertificateRejection
            is NoCommonProtocol -> println("no ALPN in common: ${why.offered}")
            else -> println(why)
        }
    },
)
```

| Failure | When |
|---|---|
| `NotOpened.TurnedAway.PortClosed` | nothing is listening on the target port |
| `NotOpened.NameNotFound` (`NoAddress`, `ResolveFailed`) | the name came to no address; [why](#why-a-name-came-to-no-address) is in the case |
| `NotOpened.NoAnswer.Silent` | no answer within `TransportConfig.connectTimeout`; `phase` says whether the connect, the address check or the handshake was waiting |
| `NotOpened.NameNotFound.ResolveFailed` with `ResolveFailure.TimedOut` | the resolver gave no address within `TransportConfig.connectTimeout`: TCP, QUIC and `openUdp` |
| `NotOpened.NotAllowed.DialRefused` | the config's [dial check](../guides/connecting-to-untrusted-addresses) allowed no address of the target |
| `NotOpened.NoNetwork.NoAllowedNetwork` | the config's [choice of networks](../guides/choosing-the-network) left none to dial over; nothing was sent |
| `NotOpened.NotAllowed.Intercepted(why)` | an [interceptor](interceptors) of yours stopped the open with `why`; nothing was dialled |
| `Untrusted(why)` | the server's certificate chain, name or pin was not trusted. It fails the dial; a session with a reconnect plan [dials on](#a-server-that-is-not-trusted) |
| `NoCommonProtocol(offered)` | TLS ALPN: the server speaks none of the protocols offered. It fails the dial; a session with a reconnect plan dials on, more and more slowly, up to every 10 minutes |
| `NotBound` (`PortTaken`, `NoSuchAddress`, `NotAllowed`, `NothingLeft`, `BadSetup`, `OwnerEnded`, `NotKnown`) | `bindTcp`, `bindQuic`, `bindUdp`: the port could not be had; each case holds where the bind was asked (`at`) |

### UDP answers the same

UDP has no connection. `openUdp` gives a socket one fixed peer and sends nothing, so a success does not say that anybody listens there.
What it answers when no socket was opened is what a TCP or QUIC dial answers for the same reason, and a `bindUdp` fails as a `bindTcp`
does. `openUdp` answers `UdpNotOpened`: the groups of `NotOpened` that a socket with no handshake can have (a peer's answer, `NoAnswer`,
`TurnedAway` and `NotSecure`, is not one of them). So a port in use, or a permission that is missing, is handled once:

```kotlin
fun whyNot(why: Failure): String =
    when (why) {
        is NotBound.PortTaken.AddressInUse -> "Port ${why.port} is in use"
        is NotBound.NotAllowed.SystemForbids -> "Not allowed to use port ${why.port}"
        is NotOpened.NotAllowed.SystemForbids -> why.access.description
        else -> textFor(why.kind)
    }
```

A `when` over the cases of one group (`NotOpened.TurnedAway`) must also name the group, or have an `else`: a case may be added to a group in a later
version. A `when` over the groups of `NotOpened`, `UdpNotOpened` or `NotBound` needs no `else`.

`platform` in such a failure holds what the system said: `PlatformDetail.Code` with the errno, or `PlatformDetail.Thrown` with an exception
that nobody classified. It is for a log.

### Why a name came to no address

`UnknownHost.ResolveFailed(name, why)` says what the resolver said, and no more:

| `ResolveFailure` | What it says |
|---|---|
| `Unexplained` | no address, and not why. The systems' own resolvers have the same words for a name that does not exist and for a DNS server that fails |
| `NotFound` | the name does not exist: from a resolver of your own (`NameResolution.Via`) that can tell |
| `TimedOut` | no answer in time |
| `NotAsked` | the name was never asked for: 16 other names were being looked up, none with an answer yet, until this connect's time was up |
| `NoNetwork` | the device has no route out |
| `Os(code)`, `Unsupported` | another error of the system; a platform without a resolver |

The kind is `Offline` for `NoNetwork`, `Busy` for `NotAsked` (the lookups in the way end), `WrongCall` for `Unsupported`, and `NoConnection` for the others.
A lookup that failed while this device has no network at all is `NoNetwork`, whatever words the resolver had for it.

On Android, the JVM and Linux, connects to one name at the same time on one network share its lookup, so a DNS server that is gone holds one
thread for that name and not one for each connect. After a move to another network a connect gets a lookup of its own.

### A server that is not trusted

What answers with a wrong certificate may not be your server: the login page of a hotel's or a plane's network answers in its place. So
`Untrusted` ends a single connect, and not a session with a reconnect plan (`Reconnect.Default`, or `Reconnect.with(Reconnect.Exponential)`):

- your protocol sends nothing to that server, because no connection was made;
- the session dials again after 30 to 60 seconds, then half as often each time, down to every 5 to 10 minutes;
- with `TransportConfig.withNetworkMonitor()` it dials at once when it is on another network. Only Android also tells when the login page lets you through on
  the same network. Linux, Apple, the JVM on a desktop and Node do not: there the session finds out at its next dial;
- `session.dialNow()` dials at once: call it when the user comes back from the login page or presses "try again". It does nothing while a link is up. On the
  same network such a dial, and one for a hint of the network, is made at most every 15 seconds;
- each time, `SessionState.Waiting.last` is the `Untrusted` with its reason, and the observer hears it as a `Level.Problem`. A pinned certificate that does not match
  is told the same way: it may be a login page, and it may be an attack.

A pinned certificate that did match and that pinning does not allow (valid for more than 14 days, not ECDSA P-256) ends the session: only another pin helps. So does a
server you verified that refuses your client certificate. A login page that answers in plain HTTP where TLS was expected presented no certificate, so it is `Untrusted` too
(`PeerCertificateRejection.NoPeerCertificate`) on the JVM, Android, Linux and Node. Apple's system does not tell that answer from a server with no TLS version in common: both are
`NotOpened` there, and are dialed again more and more slowly, up to every 10 minutes.

Calls you make on the session wait meanwhile, and are sent on the next connection. **A call whose caller stopped waiting may still be sent then**: it depends on the
protocol (see the release notes of 5.0.0-alpha13), so do not repeat a call that must not run twice only because you gave up on it. What waits is bounded by `Limits.maxInFlightOps` and, for a protocol
that says how much each call holds (`Op.sendBytes`), by `Limits.maxQueuedSendBytes`.

To end the session at the first server that is not trusted, give it a plan of your own:

```kotlin top
import com.ditchoom.sansio.*
import com.ditchoom.transport.Untrusted

@OptIn(ExperimentalSansIoApi::class)
val endsWhenUntrusted: Reconnect =
    Reconnect.with { end, attempt, now ->
        if (end is Untrusted) ReconnectDecision.GiveUp else Reconnect.Exponential.decide(end, attempt, now)
    }
```

### Why a QUIC connect to a closed port ends in a timeout

A TCP connect to a closed port is refused at once: the peer's kernel answers with a reset. UDP has no such answer. A closed UDP port may produce an ICMP "port unreachable" message, and that message is unauthenticated: anyone on the path can forge it, and a port that is closed now may be open a moment later. A network signal is a hint here, never a verdict, so `connectQuic` does not end the connect on it. A QUIC connect to a closed port therefore ends as `NotOpened.NoAnswer.Silent` (`phase` is `Handshake`), once `TransportConfig.connectTimeout` has passed.

The hint still does one useful thing. When a name has several addresses and the attempt on one of them hears port-unreachable, the next address starts at once instead of after the attempt delay (RFC 8305 section 5). The first attempt keeps running. When no address is left to start, the hint changes nothing, and the connect keeps its own time limit.

A named-module or JDK 17 application also meets two setup refusals, which name what to add: `QuicRefusal.Platform.NativesMissing` (the natives artifact) and `QuicRefusal.Platform.NativeAccessClosed` (the `--add-opens java.base/java.nio=<module>` flag; on the class path `ALL-UNNAMED`). UDP answers the second as `DatagramRefusal.NativeAccessClosed`, with the same flag text.

## After the connect

A read or a write on an open socket answers an `Outcome` too. Its failure says how the stream ended or why the call gave up:

| Failure | When |
|---|---|
| `End.PeerFinished` | the peer closed the connection in order: the normal end of a stream |
| `End.PeerReset(code)` | the peer reset the connection |
| `End.Lost(why)` | the link went away and nobody ended it (`LossKind.NetworkGone`, `LossKind.IdleTimeout`, ...) |
| `End.WeClosed(code)` | this side closed the socket |
| `DeadlinePassed(bytesTaken)` | the read or write bound passed; the socket is still open for a read |

```kotlin given="socket: TcpConnection"
socket.read { readString() }.fold(
    { text -> println(text) },
    { why ->
        when (why) {
            End.PeerFinished -> println("Peer closed the connection")
            is DeadlinePassed -> println("nothing arrived in time")
            else -> println("read failed: $why")
        }
    },
)
```

To throw instead, convert the failure: `why.asReadException(deadline)` and `why.asWriteException(deadline)` answer the matching `TransportException`.

### TLS Ends That Are Not Confirmed

Over TLS, a peer ends its stream with `close_notify`. A connection that ends without it may have been cut short or not, so once
the bytes that arrived are read, reads fail with `End.Lost` and `LossKind.EndUnconfirmed` (`TransportFailure.Closed.EndUnconfirmed` as an exception)
instead of the clean end. JVM, Android and Linux tell the two apart; Apple and Node do not. Closing a connection sends our own `close_notify` on JVM and
Android (after everything written, within the close's bound, on every OS) and on Linux (one best-effort `SSL_shutdown` as the descriptor is freed);
an aborted or failed connection sends none, so the peer sees a cut, not a finished stream.

Once this side has asked to close, the end is ours: a read that was waiting, or one that comes after, answers `End.WeClosed` even when the peer's cut
arrives while the close_notify is still being said. An end the reads had already seen stays what it was. The `ShutdownReport` of the `close(within)` that waits says it all the same: a peer that reset, or a connection that broke, while the close waited is `UnfinishedWhy.PeerGone(end)` with the typed end.

### What a close reports

Every close answers one `ShutdownReport`, a sealed tree with three leaves:

```text
sealed interface ShutdownReport {
    sealed interface Clean : ShutdownReport {     // nothing is known to be missing
        data object Confirmed : Clean             // everything arrived, seen; over HTTP: every request got its answer
        class HandedOver(val connections: Int) : Clean // all sent; for that many connections arrival cannot be seen here
    }
    class Incomplete(val unfinished: List<Unfinished>, val unseen: Int) : ShutdownReport // something IS missing; unfinished is never empty
}
```

Match `is ShutdownReport.Clean` for "nothing missing". `unseen` of an `Incomplete` counts, beside the entries, the connections whose last bytes could not be seen. A producer says
`Confirmed` only when it saw the arrival; when in doubt it says `HandedOver`. What a normal close says:

| What ends | Platform | A normal close says | The fact it rests on |
|---|---|---|---|
| TCP connection (and TLS over it) | JVM, Android, Node.js, Apple | `Clean.HandedOver(1)` | the system gives no acknowledgement counter (Network.framework shows only what it still holds, a floor), so nobody sees the last bytes arrive |
| TCP connection (and TLS over it) | Linux native | `Clean.Confirmed` while the counter reads, else `Clean.HandedOver(1)` | the kernel's own unacknowledged-byte count (`SIOCOUTQ`), read after the goodbye: the peer's system has the bytes, which is not the peer's application having read them |
| TCP listener | every platform | `Clean.Confirmed` | it sends no byte of its own |
| UDP link or channel | every platform | `Clean.Confirmed` if it sent nothing, else `Clean.HandedOver(1)` | UDP has no acknowledgement: a datagram handed to the system is never seen arriving |
| UDP loops (`DatagramLoops.close`) | every platform | `Clean.HandedOver(n)` once `n` machines were hosted, else `Clean.Confirmed` | what the machines' links sent is not seen from the loops |
| QUIC connection | every platform | `Clean.Confirmed` | every stream byte is acknowledged (`written - acked` is nothing); an end whose stream accounts could not be read out says `Clean.HandedOver(1)` |
| QUIC listener | every platform | `Clean.Confirmed` | it holds no stream data; each connection it accepted has its own report |
| HTTP/1.1, HTTP/2, HTTP/3 client, connection and server | every platform | `Clean.Confirmed` | every request got its answer, which is the peer's proof that it arrived; a request without one is an `Incomplete` entry |
| WebTransport session | native (HTTP/3) | `Clean.HandedOver(1)` | the bytes of its streams are counted by its connection's report, not by the session's close |
| WebTransport session | browser | `Clean.HandedOver(1)` | the browser's API shows no acknowledgement, only that `closed` settled |
| An owner of many (`ConnectionScope`) | every platform | `Clean.Confirmed` if every connection said so, else `Clean.HandedOver(n)` for the `n` that could not say | it adds what its connections answered; one `Incomplete` makes it `Incomplete` |

`Clean` means nothing is known to be missing; `Confirmed` says the end saw it arrive, `HandedOver` says it was sent and arrival cannot be seen here. `Incomplete` says something is missing, and lists it. There is no way to ask beforehand which one an engine will answer: on Linux it can differ per close. Match `is ShutdownReport.Clean` for "nothing missing" and the leaf only where how sure matters.


## Platform Mapping

Each platform maps its native errors to the same sealed hierarchy:

| Platform | Connection Refused | Connection Reset | Broken Pipe | Timeout | DNS Failure | TLS Error |
|---|---|---|---|---|---|---|
| **Linux** | `ECONNREFUSED` | `ECONNRESET` | `EPIPE` | `ETIMEDOUT` (at a connect: `Connect.OsTimedOut`) | `getaddrinfo` | BoringSSL |
| **JVM** | `ConnectException` | `IOException("reset")` | `IOException("Broken pipe")` | `SocketTimeoutException` | `UnknownHostException` | `SSLException` |
| **Node.js** | `ECONNREFUSED` | `ECONNRESET` | `EPIPE` | `ETIMEDOUT` | `dns.lookup` (`ENOTFOUND`, `EAI_AGAIN`) | `ERR_TLS` |
| **Apple** | POSIX "refused" | POSIX "reset" | POSIX "broken pipe" | POSIX "timed out" | DNS error type | TLS error type |

On Node.js the name is resolved by this library (`dns.lookup(host, { all: true, verbatim: true })`, the call net.js makes for its own
`autoSelectFamily`) and the addresses are raced by the same `connectRace` as on every other platform (RFC 8305 sections 4 and 5, the
configured `ConnectPacing`). Every attempt dials one literal address with `autoSelectFamily: false`, so Node's own per-attempt timer
(`net.js:1800-1805`), its `AggregateError` and `ERR_SOCKET_CONNECTION_TIMEOUT` (error-map rows N5 aggregate and N16) no longer occur: a
connect's deadline is `Timeout.Connect`, a refusal on every address is `Connect.Refused`, and a lookup failure is `UnknownHost`
(`ENOTFOUND` and `ENODATA` are `Unexplained`, `EAI_AGAIN` and `ETIMEOUT` are `TimedOut`). TLS still sends the host name as `servername`.

On Apple, a connect that Network.framework holds in `waiting` or fails is first checked against the path's own unsatisfied reason
(`nw_path_get_unsatisfied_reason`). If the user turned off cellular, Wi-Fi or local-network access for the app, the connect ends at
once with `Connect.AccessDenied` naming `NetworkAccess.CellularData`, `WifiData` or `LocalNetwork`, not at its deadline. Any other
reason (none given, an inactive VPN) falls through to the POSIX mapping, where a connect's `EHOSTUNREACH` is `HostUnreachable`.
A restricted (expensive or constrained) interface is reported as the denied `CellularData` or `WifiData`; there is no separate value.
A firewall's ICMP admin-prohibited is not told from other failures by any platform (Linux IPv4: `EHOSTUNREACH`, Linux IPv6: `EACCES`,
XNU: `ECONNREFUSED`), so `NetworkAccess` has no value for it.

### The OS destroys a socket while it connects

`Connect.LinkLost(dialed, kind, platform)` is the connect-time twin of `Closed.LinkLost`: the operating system destroyed the socket
before the connection was made, for the same `LossKind` (`DestroyedByOs`, such as Android dropping the sockets of a removed address).
Nothing was sent, and the kind is `NoConnection`, as it is for `Closed.LinkLost`: also when the network of this link went (`LossKind.NetworkGone`),
because another may be there already. If there is none, the next dial says `Offline`. The field is `why`. It is `ECONNABORTED` at a connect on Linux, Android, the JVM and
Node (Windows included: `WSAECONNABORTED`), and `EBADF` from an Apple defunct socket. A connect's `ETIMEDOUT` and `ECONNREFUSED` are unchanged.

### JVM: the errno behind a message, in any language

The JDK builds a socket exception's message from the C library's `strerror(errno)` plus a fixed suffix, and the JVM sets the
process locale at start, so on Linux with glibc, a non-English `LC_MESSAGES` and the libc catalogs installed, the text is
translated. On a Linux JVM the library asks the same libc, once and lazily, for the text of each errno it has a rule for (through
`tcp-natives`: FFM on JDK 21 and newer, JNI before) and matches the message prefix against them, so `Connect.Refused`,
`ConnectionReset`, `LinkLost` and the rest hold in any language. Android (bionic) and macOS have English-only `strerror`, so
the English words are exact there. If a Linux JVM cannot load the natives (the `tcp-natives-<host>` artifact is missing), the
English words are still tried, and an error that is then not recognised says "errno table unavailable" in its detail.

Windows: TCP runs on the same owned selector loop over `SocketChannel` as on Linux, and the JDK words a Windows socket error one
of two ways. Connect, finishConnect and shutdown build the message from a fixed English table inside the JDK (`NET_ThrowNew`,
`winsock_errors`), the same in every display language, and a read that meets `WSAECONNRESET` is the fixed `"Connection reset"`,
and a write the fixed `"Connection reset by peer"`. Those texts are read: `ConnectionReset`, `NetworkUnreachable` (a connect's
`"Network is unreachable: connect"`), `LinkLost` (`"Software caused connection abort"`, `"Host is down"`) and the rest hold in
any language. Every other read, write, accept and close error is worded by the system (`FormatMessage`), in the user's language. The JDK
does not hand over the Winsock error number, so on JDK 21 and newer the library asks the system for the text of each number it has a rule
for, as on Linux, and matches a read's or a write's message against them: a connection the system aborted (`WSAECONNABORTED`) is
`LinkLost(DestroyedByOs)` (now and then also for the peer's reset, when it arrives in the middle of a write: Windows has one word for both), one whose peer went silent (`WSAETIMEDOUT`, `WSAENETRESET`) `LinkLost(PeerUnanswered)`, in any language. What that
does not name either, and every such error on JDK 17, is `IoFault.Unmapped` (the exception's class as its code, the JDK's message as its
detail), unless the exception's type names it (`ConnectException`, `NoRouteToHostException`). At a bind the fixed
table's `"Address already in use"`, `"Cannot assign requested address"` and `"Permission denied"` are read (`Listen.*`).

### Bind failures: `Listen`

A server that cannot bind or listen fails as a `NotBound` (from `bindTcp` and `bindUdp`), by the platform's errno or code, never by
its words (the `Listen` leaf the platform said is the case): `PortTaken.AddressInUse(at, port)` (`EADDRINUSE`: it may be free later, `Busy`), `AddressNotLocal` (`EADDRNOTAVAIL`: the address is
not assigned to this host, `WrongCall`) and `PermissionDenied(port)` (`EACCES`: a reserved port without the privilege, or a
security module; `Declined`). A connect that finds no local port to connect from
(`EADDRNOTAVAIL` at a connect: the ephemeral range is used up) is `Connect.NoLocalPort`, and one the system's own TCP gave up on
(the SYNs went unanswered, `ETIMEDOUT` at a connect) is `Connect.OsTimedOut`, which is not `Timeout.Connect`: that is the deadline you set.

### What no row names: `CallRejected` and `Unmapped`

No leaf is a catch-all with a guessed kind. A platform code with no row is `IoFault.Unmapped(site, code, platform)`: `site` is the call
(`SocketOperation.Connect`, `Read`, `Write`, `Accept`, `Listen`, `Shutdown`, `Open`), `code` is the raw `PlatformCode` (`Errno`, `Nw`,
`Node`, or `Jdk` for a JDK exception that carries none) and `platform` is the platform's words, diagnostic only. Its kind is `Unexpected`. A field report that names the code gets it a row in the next release.
`IoFault.CallRejected(operation, code)` is the platform refusing a call because of how this library made it (an operation before the connect
finished, a bad argument to our own call): `Unexpected` too.

## JVM Interop

On JVM and Android, the one exception that is thrown for a failure, `TransportException`, extends `java.lang.Exception`, not `java.io.IOException`.
A `catch (e: IOException)` does **not** catch it: catch `TransportException` and read `e.failure` for the leaf, or `e.failureFacts()` for the facts of any
module's exception. Every exception of ours carries a `Failure`, so the kind is `e.failure.kind` in all of them.
The JDK's own `IOException` is caught inside the library and comes back as a `TransportException` or, in a result, as a `Failure`.
