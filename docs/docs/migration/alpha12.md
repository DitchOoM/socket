---
sidebar_position: 0
title: Migrating from 5.0.0-alpha11 to 5.0.0-alpha12
---

# Migrating from 5.0.0-alpha11 to 5.0.0-alpha12

**Do you need to do anything?** Yes, if your code

- has a `when` without `else` over `TlsFault`, `FileFailure`, `QuicConnectionEnd` or `QuicSocketFault`, or over `TlsSetupStep` or `SilentWait`,
- reads `TrustFailure.Alerted.alert`, or catches `NoCommonProtocol` as a `Rejected`,
- calls `sync` of an open file,
- names `Fragmentation`, or uses an API behind one of the opt-in markers in the tables at the end.

`SilentWait.HeadAfterStop(code)` is new: an HTTP/3 server stopped taking the request's content, with `code`, and then sent no answer
within the silence limit.

The compiler finds every site but one: a `when` that has an `is Rejected` branch still compiles, and `NoCommonProtocol` no longer
goes there.

## A TLS alert of the peer has a type

An alert the peer sent arrives as `TlsFault.RefusedByPeer`, with its number and the step it came in, on every platform and for QUIC
too. alpha11 gave it as `TlsFault.HandshakeFailed` or `TlsFault.Platform` with a text. `TlsFault.RefusedByPeerAs` is the same where the
platform tells only that it was one of a few alerts (Apple). `failure.retry` says whether the same call can work later.

```kotlin skip="alpha11 API: the code this page replaces"
// alpha11
when (fault) {
    is TlsFault.HandshakeFailed -> show(fault.description)
    // ... the other cases
}
```

```kotlin given="fault: TlsFault"
// alpha12
when (fault) {
    is TlsFault.RefusedByPeer -> println("the peer said ${fault.alert.label} during ${fault.phase}")
    is TlsFault.RefusedByPeerAs -> println("the peer said one of ${fault.oneOf}")
    else -> println(fault.description)
}
```

`TrustFailure.Alerted.alert` is a `TlsAlert` too:

```kotlin skip="alpha11 API: the code this page replaces"
// alpha11
if (why is TrustFailure.Alerted && why.alert == 48) println("unknown CA")
```

```kotlin given="why: TrustFailure"
// alpha12: compare the alert, or read why.alert.number
if (why is TrustFailure.Alerted && why.alert == TlsAlert.UnknownCa) println("unknown CA")
```

`TlsSetupStep` has one more entry, `HandshakeThread`: no thread was free to start a handshake. Another try may work.

## No protocol in common: `Unavailable`, not `Rejected`

`NoCommonProtocol` still fails the dial, and `retry` still says that the same dial fails the same way. It is an `Unavailable` now, so a
session with a reconnect plan dials on, more and more slowly, up to every 10 minutes: a server that is being updated comes back.

```kotlin skip="alpha11 API: the code this page replaces"
// alpha11: NoCommonProtocol came to the first branch
when (why) {
    is Rejected -> stop(why)
    else -> tryLater(why)
}
```

```kotlin skip="alpha12 API: since alpha16 ask why.kind"
// alpha12: name it if you want to stop for it
when (why) {
    is NoCommonProtocol -> println("no protocol in common: ${why.offered}")
    is Rejected -> println("will not work as asked: $why")
    else -> println("may work later: $why")
}
```

## A server that refuses your certificate

A server you verified that refuses your client certificate, or that you have none, ends the connection for good: `End.Lost` has a new field,
`retry`, which is `NotAsIs` then and `Transient` otherwise (since alpha16 its `kind`: `Declined.LoginNeeded`, or `NoConnection`), and `Reconnect.Exponential` stops on it. On a QUIC connection the end is the
new case `QuicConnectionEnd.Refused.ClientCertificate`, with the `alert` and the server's `reason`. Give it a branch where a `when` over
`QuicConnectionEnd` or `QuicConnectionEnd.Refused` has no `else`.

```kotlin skip="the name of alpha12: since alpha17 it is QuicConnectionEnd.Refused.Certificate.Ours"
when (end) {
    is QuicConnectionEnd.Refused.ClientCertificate -> println("our certificate was refused: ${end.alert}")
    else -> println("ended: $end")
}
```

`QuicSocketFault.Repeated` is gone: no path makes it any more. Delete its branch.

## Files (`:file`)

`sync` answers the `Durability` it reached, no longer `Unit`: the one you asked for or a stronger one, or `InSystem` on a volume that keeps
neither. A block that ended in `sync(…)` has another type now:

```kotlin skip="alpha11 API: the code this page replaces"
// alpha11
suspend fun save(fs: FileSystem, path: FilePath, record: ReadBuffer): Outcome<Unit> =
    fs.append(path) {
        append(record).orReturn { return Outcome.failed(it) }
        sync(Durability.OnDisk)
    }
```

```kotlin top
import com.ditchoom.file.*
import com.ditchoom.file.path.FilePath // since alpha17; in alpha12 it was com.ditchoom.file.FilePath

// alpha12
@OptIn(ExperimentalIoApi::class)
suspend fun save(fs: FileSystem, path: FilePath, record: ReadBuffer): Outcome<Durability, Failure> =
    fs.append(path) {
        append(record).orReturn { return Outcome.failed(it) }
        sync(Durability.OnDisk)
    }

// or let the append do it: it fails when the level was not reached
@OptIn(ExperimentalIoApi::class)
suspend fun saveInOne(fs: FileSystem, path: FilePath, record: ReadBuffer): Outcome<FilePosition, Failure> =
    fs.append(path) { append(record, Durability.OnDisk) }
```

`FileFailure` has three more cases:

| Case | What it says | What to do |
|---|---|---|
| `AppendFailed(at, stored, why)` | `stored` bytes of the append are in the file, from `at` on | append the rest of the same bytes, not all of them again. A full disk that cut an append short is this now, with `NoSpace` as its `why` |
| `SyncFailed(why)` | what was written since the last good sync may be lost; every later call to write or sync this open file answers it too | write what must last into a new file |
| `NameNotDurable(path, why)` | `replace` put the new file in place, but a power loss may bring the old one back | on Windows this is every `replace` with a durability: a program there cannot sync a directory |

`write { }` and `append { }` now also fail when closing the file failed. An engine of your own (`@InternalIoApi`) answers `Outcome<Unit>`
from `close()` and implements `syncDirectory` and `lock`.

**Android:** the library adds an entry to your merged manifest, the `InitializationProvider` of `androidx.startup` with
`com.ditchoom.file.FileInitializer`. It keeps the application's `Context` so that `PowerSource.System` can read the battery, and starts
nothing. To leave it out (the power is then `Power.Unknown`, and the default policy waits for the drive on every save):

```xml
<!-- AndroidManifest.xml of the app; <manifest> declares xmlns:tools="http://schemas.android.com/tools" -->
<provider
    android:name="androidx.startup.InitializationProvider"
    android:authorities="${applicationId}.androidx-startup"
    android:exported="false"
    tools:node="merge">
    <meta-data
        android:name="com.ditchoom.file.FileInitializer"
        tools:node="remove" />
</provider>
```

## Datagrams

| alpha11 | alpha12 |
|---|---|
| `Fragmentation.DontFragment` | `Fragmentation.Forbidden` |
| `import com.ditchoom.udp.Fragmentation` | `import com.ditchoom.io.datagram.Fragmentation` |
| `import com.ditchoom.io.datagram.LinkInfo` | `import com.ditchoom.sansio.LinkInfo`, the same class a byte session has |
| `import com.ditchoom.io.datagram.LinkFact`, `LinkFact("name", unsaid)` | `import com.ditchoom.sansio.LinkKey`, `LinkKey("name", unsaid)` |
| `LinkInfo.Builder().put(fact, value).build()` | `LinkInfo.Nothing.with(fact, value)` |
| a `DatagramMachine` without `onCut` | write `onReady` and `onCut`: neither has a body |
| `class Dtls(upper: DatagramMachine) : DatagramMachine by upper` | `class Dtls(upper: DatagramMachine) : PassingLayer(upper)`: news is passed on, `onDatagram` and `onFlush` are yours to write |
| `when (why)` over the leaves of `PeerRefusal.Unreachable` | its three parents: `is NobodyListens`, `is Rejected`, `is NoRoute` (`Unreachable.Host` is a `NoRoute`) |
| `when (why)` over the leaves of `LinkRefusal.Broken` | `is Taken`, `is NotOffered`, `is Failed` |
| `when (why)` over the leaves of `NotNow` | `is UntilReady`, `is UntilLater` |
| `when (why)` over the kinds of `LinkRefusal`, `PeerRefusal` | one more each: `LinkRefusal.Layer` (a layer's own end), `PeerRefusal.SendFailed` (the send to one peer failed for the reason it holds) |
| `when (why)` over the kinds of `OpenRefusal` | add an `else`: there will be more |
| `Broken.Os(errno)`, `Group.Os(errno)` | `Broken.Os.of(errno)`, `Group.Os.of(errno)`, which answer `Unnamed` for a number that is none |
| `Pin.Refused(cause)` with any refusal | `Pin.NetworkGone`, `Pin.NotPermitted`, or `Pin.Refused(cause)` with a `Broken` |

## Opt-in APIs

Only code that opted in to these markers is concerned. They may change in any release.

| Marker | alpha11 | alpha12 |
|---|---|---|
| `@InternalSocketApi` | `OutcomeOpen` | removed: extend `DialOpen`, which is abstract and takes a `Releases` |
| | `OpenAttempt()` | `OpenAttempt(releases)`, with `release` to implement |
| | `com.ditchoom.transport.heldUntilReturned` | `com.ditchoom.io.heldUntilReturned`, behind `@InternalIoApi`: `release` comes first and the block last |
| | `DescriptorBudget()` | no public constructor |
| `@InternalDatagramLoopApi` | `LinkSpecBuilder(bind)`, `PortShare` | `LinkSpec.of(bind)` with its `with…` functions |
| | `DatagramLoops(engine, …)` | `DatagramLoops` is an interface: `DatagramEngines.ofThisHost(factory)`, then `loops(…)` of `EngineFound.Ready` |
| | `LinkBind.Group(…)`, `LinkBind.Wildcard(…)` | `LinkBind.Group.of(…)`, `LinkBind.Wildcard.of(…)` |
| | `GroupChange.Refused` with an `OpenRefusal` | with a `DatagramRefusal.Group` |
| `@InternalIoApi` | `ByteLink.write(List<…>, …)` | `ByteLink.write(Portion, …)`; `writeAll(list, …)` cuts a list into portions |
| `@InternalHttpApi` | `CallEvents` | three more functions: `requestMoved()`, `requestLeft()` and `requestStopped(code)`. A `ClientConnection` of your own calls the last instead of `requestLeft()` when its peer stops taking the content |
| | `ConnectionStanding` | one more case, `Suspect` |
| | `MessageContent` | `wrote(bytes)`, with a default: the connection wrote so many bytes of the content |
| `@InternalQuicApi` | `QuicListener.closeAll()` without an answer | it answers a `ShutdownReport` |
