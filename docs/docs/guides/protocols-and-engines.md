---
sidebar_position: 2
title: "Writing a Protocol or an Engine: @EngineApi"
---

# Writing a Protocol or an Engine: `@EngineApi`

An application never needs this page. `connectTcp`, `bindUdp`, `connectQuic`, `HttpClient` and everything they answer ask for no opt-in to it.

## Who needs it

| You write | You build on | Markers to opt in to |
|---|---|---|
| an application | the connections, streams and datagram flows | none of these |
| a protocol over datagrams (DNS, STUN, your own) | `DatagramMachine`, `DatagramOutlet`, `DatagramLoops` | `EngineApi`, `ExperimentalSansIoApi` |
| a protocol over a byte stream (MQTT, WebSocket) | `Machine` and `Session` of `:sans-io`; `Owned` and `ConnectionScope.admit` where your client belongs to an owner | `ExperimentalSansIoApi`, and `EngineApi` for `Owned` |
| a protocol that moves between Wi-Fi and mobile by its own means (ICE) | `StandbyClaims` of `:transport-network` | `EngineApi`, `ExperimentalSansIoApi` |
| something that carries bytes or datagrams (a relay, a tunnel, a test network) | `ByteLink`, `DatagramLink` | `EngineApi`, `ExperimentalSansIoApi` |
| a connection with many streams that reset and stop, and protocols are to run on them | `StreamsTransport` of `:io`, tested with `StreamsTransportContract` of `:io-testkit` | `EngineApi`, `ExperimentalSansIoApi` |

`EngineApi` is in `com.ditchoom:sans-io`, which every module of the library brings along: nothing new to depend on.

```kotlin skip="Gradle build script"
// build.gradle.kts, in the module that has the protocol
kotlin {
    compilerOptions {
        optIn.add("com.ditchoom.sansio.EngineApi")
        optIn.add("com.ditchoom.sansio.ExperimentalSansIoApi")
    }
}
```

## What it promises

- **Within a minor line (5.0.x) nothing under `@EngineApi` is removed or changes its shape.** A protocol compiled against one release runs with the next.
- **An interface you implement gets no new member without a body.** A `sealed` type or an enum gets no new case in a minor release either, unless its KDoc says that it may
  grow (`DatagramRefusal`'s leaves, `LinkWaits`): there keep an `else`.
- **Until the beta an alpha may still change it.** The release note then has a table of what to write instead.
- **Some interfaces are yours to use and not to implement**: `DatagramEngine`, `DatagramLoops`, `DatagramLoop`, `LinkPaths`, `LinkGroups`. The compiler asks for an
  internal marker when a class implements one, so that they can grow.

The `Internal…Api` markers (`InternalIoApi`, `InternalSocketApi`, `InternalDatagramLoopApi`, …) promise nothing, in no release. They are for this library's own modules. If
your protocol needs something behind one of them, say so: it is missing from `@EngineApi`.

## A connection of your own that an owner ends

A client of your protocol that is opened on a `ConnectionScope` is ended by it: gracefully, at once, or because the block threw. It implements `Owned`, and each end answers a
`ShutdownReport`, in your own `Unfinished` type. `shutdownReportOf` and `handedOver` make the report: what is missing, or nothing and how sure that is.

```kotlin top
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.Unfinished
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Owned
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.handedOver
import com.ditchoom.transport.shutdownReportOf
import kotlin.time.Duration

/** What a client of this protocol left: [unanswered] questions. */
@OptIn(ExperimentalSansIoApi::class)
class QuestionsUnfinished(override val at: Where.Link, override val why: UnfinishedWhy, val unanswered: Int) : Unfinished {
    override fun describe(out: FactWriter) = out.put("unanswered", unanswered.toLong())
}

@OptIn(EngineApi::class, ExperimentalSansIoApi::class)
abstract class OwnedQuestions(override val at: Where.Link, override val onThrow: OnThrow) : Owned {
    /** How many questions have no answer yet; [awaitAnswers] returns when it is none, or when the connection is over. */
    abstract val unanswered: Int

    abstract suspend fun awaitAnswers()

    /** The owner cancels this at its limit and calls [endImmediately] then. */
    override suspend fun endGracefully(by: ScopeEnd, within: Duration): ShutdownReport {
        awaitAnswers()
        return report(UnfinishedWhy.LimitReached)
    }

    override suspend fun endImmediately(by: ScopeEnd, why: UnfinishedWhy): ShutdownReport = report(why)

    private fun report(why: UnfinishedWhy): ShutdownReport =
        if (unanswered > 0) shutdownReportOf(QuestionsUnfinished(at, why, unanswered)) // Incomplete: something is missing
        else shutdownReportOf(emptyList()) // Clean.Confirmed: every question was answered, so every one arrived
}

/** For a protocol that hears no answer: everything was sent, and nobody here can see it arrive. */
@OptIn(EngineApi::class)
fun sentWithoutAnAnswer(): ShutdownReport = handedOver()
```

## A whole protocol over datagrams

The echo service: it sends every datagram back to who sent it. The protocol is a *machine*. It has no socket, no clock and no coroutine; it is told what arrived and writes what
it owes when it is asked. That is why a test can drive it with a list of datagrams.

```kotlin top
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put

@OptIn(EngineApi::class, ExperimentalSansIoApi::class)
class Echo(private val memory: BufferFactory) : DatagramMachine {
    private class Owed(val to: PeerKey, val on: PeerKey, val bytes: PlatformBuffer)

    private val owed = ArrayDeque<Owed>()

    override fun onReady(peer: PeerKey, on: PeerKey, info: LinkInfo, now: Nanos) = Unit

    /** The payload is lent for this call: what is needed later is copied. Beyond 64 waiting answers a datagram is dropped, as a network does. */
    override fun onDatagram(d: Arrived, now: Nanos) {
        if (owed.size == 64 || d.payload.remaining() == 0) return
        val copy = memory.allocate(d.payload.remaining().bytes)
        copy.write(d.payload)
        copy.resetForRead()
        owed.addLast(Owed(d.from, d.on, copy))
    }

    override fun onCut(from: PeerKey, on: PeerKey, now: Nanos) = Unit

    override fun onPeerRefused(peer: PeerKey, on: PeerKey, why: DatagramRefusal.PeerRefusal, now: Nanos) = Unit

    override fun onLinkLost(on: PeerKey, why: DatagramRefusal.LinkRefusal, now: Nanos) {
        val gone = owed.filter { it.on == on }
        owed.removeAll(gone)
        for (answer in gone) answer.bytes.freeIfNeeded()
    }

    /** The only place that writes. What finds no room stays first in line; the host asks again when there is room. */
    override fun onFlush(out: DatagramOutlet, now: Nanos): DatagramWake {
        while (owed.isNotEmpty()) {
            val next = owed.first()
            if (out.put(next.to, next.on, next.bytes) == Put.Full) break
            owed.removeFirst().bytes.freeIfNeeded()
        }
        return DatagramWake.Idle
    }
}
```

A loop runs it. The library opens the socket, waits, reads and writes; one thread serves as many machines as you give it.

```kotlin top
import com.ditchoom.io.MonotonicClock
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.LinkAdded
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.udp.DatagramEngines
import com.ditchoom.udp.DatagramLoops
import com.ditchoom.udp.EngineFound
import com.ditchoom.udp.LinkBind
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.udp.LinkSpec
import com.ditchoom.udp.LoopCommand
import com.ditchoom.udp.LoopEnd
import com.ditchoom.udp.Opened
import com.ditchoom.udp.WildcardStack

/** Serves [Echo] on [port] until the answer is closed. */
@OptIn(EngineApi::class, ExperimentalSansIoApi::class)
suspend fun serveEcho(port: Int, memory: BufferFactory = BufferPool.io): DatagramLoops {
    val loops =
        when (val found = DatagramEngines.ofThisHost(memory)) {
            is EngineFound.Ready -> found.loops(MonotonicClock)
            is EngineFound.Unavailable -> error("no UDP on this platform: ${found.why}")
        }
    val session = loops.host(Echo(memory))
    val spec = LinkSpec.of(LinkBind.Wildcard.of(WildcardStack.Dual).withPort(port), NetworkBinding.DefaultRoute)
    // An open may wait for the system: never on the loop's thread, nor on the main thread.
    when (val opened = withContext(Dispatchers.Default) { loops.engine.open(spec) }) {
        is Opened.Link ->
            session.post(
                object : LoopCommand {
                    override fun run(host: DatagramHost, now: Nanos) {
                        if (host.add(opened.local, opened.link) != LinkAdded.Added) opened.link.close()
                    }

                    // The machine ended before this ran: the socket is still ours to close.
                    override fun gone(how: LoopEnd) {
                        opened.link.close()
                    }
                },
            )
        is Opened.Refused -> {
            loops.close()
            error("port $port: ${opened.refusal}")
        }
    }
    return loops
}
```

What this did not need: an `Internal…Api` marker, a thread of your own, or a receive buffer per session.

## The mobile network beside a Wi-Fi that stops answering

`StandbyLink` is the policy an application sets, the same for every protocol: `OnDemand` asks for mobile only when answers are late or the path is silent, and gives it back
after 30 seconds unless it then carries. `StandbyClaims` does that for a protocol: it asks, waits and gives back, and shares one pace with every other connection of the
process, so ten calls and three QUIC connections on one bad Wi-Fi turn the radio on no oftener than one would. It opens no socket and moves nothing. That is your protocol's.

You tell it facts, and nothing of how you know them: how the path that carries answers (`PathAnswers`), what the default network is, which network carries, and what your
sockets do on each radio. You call it at each wake, in this order:

```kotlin top
import com.ditchoom.address.AroundVpn
import com.ditchoom.network.StandbyLink
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.BesideDefault
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.network.HoldWatcherOn
import com.ditchoom.transport.network.StandbyClaims
import com.ditchoom.transport.network.StandbyFacts
import com.ditchoom.transport.network.StandbyNow
import com.ditchoom.transport.network.StandbySource
import com.ditchoom.transport.network.beside
import com.ditchoom.transport.network.standbySourceOfThisDevice

/** Your protocol's own default: what it sends stays in a VPN. */
val MY_AROUND_VPN = AroundVpn.Never

/** What your protocol does itself: a machine, a call, a session. */
@OptIn(EngineApi::class)
interface MyPaths {
    fun facts(): StandbyFacts

    /** Opens a socket with [binding] and checks it beside the path that carries, unless one is open there. */
    fun openBeside(binding: NetworkBinding)

    /** Closes what was opened and does not carry yet; answers which give-up this is, counted from 1. */
    fun giveUp(): Long
}

@OptIn(EngineApi::class, ExperimentalSansIoApi::class)
class MyStandby(source: StandbySource.Claimable, private val paths: MyPaths, scope: CoroutineScope, wake: () -> Unit) {
    private val claims = StandbyClaims(source, HoldWatcherOn(scope, wake = wake), MY_AROUND_VPN) { paths.giveUp() }

    fun wants(link: StandbyLink) = claims.wants(link)

    /** After each check's answer or silence, each change of the default network, and each `wake`. */
    fun look() {
        claims.ask(paths.facts())
        when (val now = claims.attached(paths.facts())) {
            is StandbyNow.Attached ->
                when (val beside = MY_AROUND_VPN.beside(paths.facts().route)) {
                    is BesideDefault.May -> paths.openBeside(beside.on(now.pin))
                    is BesideDefault.No -> Unit
                }
            is StandbyNow.Unattached -> Unit
        }
        claims.settle(paths.facts())
    }

    fun end() = claims.release()
}

/** Only Android and iOS have a radio to ask for; elsewhere there is nothing to run. */
@OptIn(EngineApi::class, ExperimentalSansIoApi::class)
fun standbyOf(paths: MyPaths, scope: CoroutineScope, wake: () -> Unit): Result<MyStandby> =
    when (val source = standbySourceOfThisDevice) {
        is StandbySource.Claimable -> Result.success(MyStandby(source, paths, scope, wake))
        is StandbySource.None -> Result.failure(UnsupportedOperationException())
    }
```

- **Call it from one place at a time**: your loop's thread, or one coroutine. `wake` comes from a coroutine of `scope` and only hands over to that place.
- **`PathAnswers.Unsettled` claims nothing**: say it for a path that was never heard on, or while you could not leave for another network anyway.
- **An application that asks for `KeepReady` where no radio can be held** is refused where it asks: `standbySourceOfThisDevice.grants(link)` says so.
- **Your protocol says whether it goes around a VPN**, and there is no default that says it for you. With `AroundVpn.Never` nothing is claimed beside a VPN: what you send stays in the
  tunnel. A socket is put on a network by a `NetworkBinding`, and only `BesideDefault.May` makes one, so a protocol that did not ask does not compile. Ask as you open, and not
  before: a VPN may have come up since. An app overrides your default with `TransportConfig.withAroundVpn`.
- **A test gives its own `StandbySource.Claimable` and its own clock**, and then an hour of bad Wi-Fi takes milliseconds.

## A link of your own

Implement `DatagramLink` when *you* are what carries the datagrams: a relay (TURN), a tunnel, a network that loses what it is told to lose. A link never suspends and never
blocks. `send` takes what there is room for and says what became of each record; `receive` hands over what waits; `waits` says how the loop learns of news. A link that is called
back answers `LinkWaits.Callbacks(wake)` and calls `wake.fire()` from any thread. A host (`DatagramHost`) then runs any machine over it, the ones of this library included.

`ByteLink` is the same for a byte stream: it suspends, and one call at a time is made in each direction.
