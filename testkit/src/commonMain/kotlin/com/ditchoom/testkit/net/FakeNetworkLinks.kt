@file:OptIn(
    InternalSocketApi::class,
    ExperimentalAtomicApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
)

package com.ditchoom.testkit.net

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dialed
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.tcp.ArrivalAtClose
import com.ditchoom.tcp.ClientRecording
import com.ditchoom.tcp.ConnectionPort
import com.ditchoom.tcp.MemoryLink
import com.ditchoom.tcp.PlatformTcpListener
import com.ditchoom.tcp.RecordableClient
import com.ditchoom.tcp.TcpClientEngine
import com.ditchoom.tcp.TcpEngine
import com.ditchoom.tcp.TcpException
import com.ditchoom.tcp.TcpFailure
import com.ditchoom.tcp.asked
import com.ditchoom.testkit.FakeTcpConnection
import com.ditchoom.testkit.fault.ImpairmentEngine
import com.ditchoom.testkit.fault.UnitDecision
import com.ditchoom.transport.Counted
import com.ditchoom.transport.DialRoute
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkHere
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.time.Duration
import com.ditchoom.address.Dial as DialTo

/** What a stream's sender hands the crossing: bytes it sent, or its close. */
private sealed interface Crossing {
    val sentAt: Duration

    class Bytes(
        val bytes: ReadBuffer,
        override val sentAt: Duration,
    ) : Crossing

    class Close(
        override val sentAt: Duration,
    ) : Crossing

    /** The path resets the stream once what was sent before has arrived. */
    class Reset(
        override val sentAt: Duration,
    ) : Crossing

    /** The path loses the stream for [kind] once what was sent before has arrived. */
    class Lose(
        val kind: LossKind,
        override val sentAt: Duration,
    ) : Crossing
}

/** Bytes written on a socket before it has a peer: nothing carries them. */
internal class Wire {
    val leg = AtomicReference<Leg?>(null)
}

/**
 * One direction of a stream: crossings leave in the order they were sent and arrive in that order, each after the path's
 * delay, a dropped one after the retransmission timeout and everything behind it after that.
 */
internal class Leg(
    private val net: FakeNetwork,
    private val to: NetSocket,
    private val whole: Link,
) {
    @Suppress("UNDELIVERED_ELEMENT") // The leg is its one reader, cancelled only when the leg is: what still crosses is lost with it.
    private val queue = Channel<Crossing>(Channel.UNLIMITED)
    private val job: Job = net.scope.launch(CoroutineName("the bytes on their way")) { run() }

    /** Bytes sent on this leg and not yet taken by the other end. */
    private val onTheWay = AtomicLong(0L)

    fun carry(bytes: ReadBuffer) {
        onTheWay.addAndFetch(bytes.remaining().toLong())
        queue.trySend(Crossing.Bytes(bytes, net.now()))
    }

    /** What the other end took of what was sent: all of it, or, once the stream is broken, what never arrived is known missing. */
    fun arrival(): ArrivalAtClose {
        val missing = onTheWay.load()
        return if (missing > 0L && whole.isBroken) ArrivalAtClose.Missing(Counted.Known(missing.bytes)) else ArrivalAtClose.All
    }

    fun close() {
        queue.trySend(Crossing.Close(net.now()))
    }

    /** The socket this leg carries for was closed by its owner, not only its sending side. */
    fun closed() {
        ownerClosed.store(true)
        close()
        whole.closed()
    }

    private val ownerClosed = AtomicReference(false)

    val isOwnerClosed: Boolean get() = ownerClosed.load()

    /** Nothing more is sent: the leg is over once what was sent has arrived. */
    fun lastSent() {
        queue.close()
    }

    /** The stream is lost for [kind] after every crossing sent before this one has arrived: what was written is read first. */
    fun lose(kind: LossKind) {
        queue.trySend(Crossing.Lose(kind, net.now()))
    }

    /** The stream is reset after every crossing sent before this one has arrived. */
    fun reset() {
        queue.trySend(Crossing.Reset(net.now()))
    }

    /** The socket this leg carries for was aborted by its owner. */
    fun aborted() {
        whole.closed()
        reset()
    }

    fun cancel() {
        job.cancel()
        queue.close()
    }

    private suspend fun run() {
        var path = net.path()
        var engine = ImpairmentEngine(path.faults)
        var arrivedAt = Duration.ZERO
        for (crossing in queue) {
            val current = net.path()
            if (current !== path) {
                path = current
                engine = ImpairmentEngine(path.faults)
            }
            var extra = Duration.ZERO
            if (crossing is Crossing.Bytes) {
                if (engine.terminatesAt(engine.nextExpectedIndex)) {
                    whole.reset()
                    return
                }
                extra =
                    when (val fate = engine.decide()) {
                        UnitDecision.Dropped -> path.retransmit
                        is UnitDecision.Delivered -> fate.copies.first().afterDelay
                    }
            }
            val due = maxOf(arrivedAt, crossing.sentAt + path.oneWay + extra)
            val now = net.now()
            // Compared before subtracted: a real-time wait lets the test scheduler run a far timer, the virtual clock reads
            // INFINITE, and INFINITE minus INFINITE is undefined. A crossing due at or before now, however far, has no wait.
            if (due > now) delay(due - now)
            net.awaitConnected()
            arrivedAt = maxOf(due, net.now())
            when (crossing) {
                is Crossing.Bytes -> {
                    val size = crossing.bytes.remaining().toLong()
                    to.enqueue(crossing.bytes)
                    onTheWay.addAndFetch(-size)
                }
                is Crossing.Close -> to.finish()
                is Crossing.Reset -> {
                    whole.reset()
                    return
                }
                is Crossing.Lose -> {
                    whole.sever(crossing.kind)
                    return
                }
            }
        }
    }
}

/** A stream between two sockets: its two legs, and what ends it for both. */
internal class Link(
    net: FakeNetwork,
    private val client: NetSocket,
    private val server: NetSocket,
    val from: String,
    val to: String,
) {
    private val up = Leg(net, server, this)
    private val down = Leg(net, client, this)

    private val live = AtomicReference(true)

    init {
        client.wire.leg.store(up)
        server.wire.leg.store(down)
        client.linked(this)
        server.linked(this)
    }

    private val closed = AtomicReference(false)

    /** Neither the path nor one of its two ends has ended it. */
    val isLive: Boolean get() = live.load() && !closed.load()

    /** The path or an end reset or lost the stream: what was still on its way will not arrive. */
    val isBroken: Boolean get() = !live.load()

    /** Whether the client was put on [network]. */
    fun goesOver(network: NetworkHere): Boolean =
        when (val route = client.route) {
            DialRoute.OfTheSystem -> false
            is DialRoute.Over -> route.network == network
        }

    /** One end was closed by its owner; what it still sent arrives, and the other end reads on to the end. */
    fun closed() {
        closed.store(true)
        if (up.isOwnerClosed && down.isOwnerClosed) {
            up.lastSent()
            down.lastSent()
        }
    }

    /** The path lost the stream for [kind]: both ends read and send `Lost`, and what was crossing is gone. */
    fun sever(kind: LossKind) {
        if (!live.compareAndSet(expectedValue = true, newValue = false)) return
        up.cancel()
        down.cancel()
        client.lose(kind)
        server.lose(kind)
    }

    /** The stream was reset, as a path fault says: both ends read `PeerReset` and sends fail. */
    fun reset() {
        if (!live.compareAndSet(expectedValue = true, newValue = false)) return
        up.cancel()
        down.cancel()
        client.reset()
        server.reset()
    }
}

/** One end of a stream, a socket whose peer is another socket of the same [FakeNetwork]. */
internal class NetSocket private constructor(
    private val config: TransportConfig,
    private val net: FakeNetwork,
    /** The network a dial put this end on; the system's own for an accepted one. */
    internal val route: DialRoute,
    internal val wire: Wire,
) : FakeTcpConnection(
        config.readPolicy,
        config.writePolicy,
        MemoryLink(DEFAULT_MAX_FRAME_BYTES, {
            wire.leg.load()?.carry(it)
        }, net.clocks.monotonic, net.dispatcher, config.bufferFactory, {
            // The end follows what this side still owed: a close that returned before its queued messages left must not overtake them.
            wire.leg.load()?.closed()
        }),
    ),
    TcpClientEngine,
    RecordableClient {
    constructor(config: TransportConfig, net: FakeNetwork, route: DialRoute) : this(config, net, route, Wire())

    init {
        net.made(this)
    }

    private val closes = AtomicInt(0)

    /** Whether [close] was called more than once. */
    internal val closedTwice: Boolean get() = closes.load() > 1

    /** Where this end tells a failed test's replay, set by the recording network when the test is kept; empty (nothing told) otherwise. */
    private val recording = AtomicReference<Recorded>(Recorded.Off)

    private sealed interface Recorded {
        object Off : Recorded

        class On(
            val into: ClientRecording,
        ) : Recorded
    }

    override fun recordInto(recording: ClientRecording) = this.recording.store(Recorded.On(recording))

    var local: Int = 0
    var remote: Int = 0

    /** The stream this socket is one end of, once it has one: what a test's peer ends with a reset or a loss. */
    private val whole = AtomicReference<Whole>(Whole.Unlinked)

    private sealed interface Whole {
        object Unlinked : Whole

        class Of(
            val link: Link,
        ) : Whole
    }

    internal fun linked(link: Link) = whole.store(Whole.Of(link))

    /** The stream is reset, as a path fault says (a test's peer ends a connection that way). */
    internal fun resetWhole() =
        when (val now = whole.load()) {
            Whole.Unlinked -> Unit
            is Whole.Of -> now.link.reset()
        }

    /** The stream is lost, as a path fault says. */
    internal fun severWhole(kind: LossKind) =
        when (val now = whole.load()) {
            Whole.Unlinked -> Unit
            is Whole.Of -> now.link.sever(kind)
        }

    /** The stream is lost, as a path fault says, once the bytes this end wrote have arrived at the other. */
    internal fun loseAfterDelivery(kind: LossKind) = wire.leg.load()?.lose(kind)

    /** The stream is reset, as a path fault says, once the bytes this end wrote have arrived at the other. */
    internal fun resetAfterDelivery() = wire.leg.load()?.reset()

    /** Whether this end has a peer: a client before its connect is not open, as a real one is not. */
    private val connected = AtomicReference(false)

    internal fun connected() = connected.store(true)

    /** What this end's peer took of what was sent: the stream's own count ([Leg.delivery]); all of it when nothing was on a stream. */
    override fun arrivalAtClose(): ArrivalAtClose = wire.leg.load()?.arrival() ?: ArrivalAtClose.All

    override val isOpen: Boolean get() = connected.load() && super<FakeTcpConnection>.isOpen

    override suspend fun open(to: DialTo) {
        when (val recorded = recording.load()) {
            Recorded.Off -> net.dial(this, currentHost(), to, config)
            is Recorded.On -> recorded.into.open(this, to) { net.dial(this, currentHost(), to, config) }
        }
        connected()
    }

    override suspend fun closeWrite(): Outcome<Unit, TransferFailed> =
        when (val recorded = recording.load()) {
            Recorded.Off -> halfClose()
            is Recorded.On -> recorded.into.closeWrite { halfClose() }
        }

    private suspend fun halfClose(): Outcome<Unit, TransferFailed> = super<FakeTcpConnection>.closeWrite().also { wire.leg.load()?.close() }

    // The link ends the stream for the peer itself once what was owed has left (see MemoryLink's onClosedGracefully).
    override suspend fun close() {
        closes.fetchAndIncrement()
        super<FakeTcpConnection>.close()
    }

    /** A reset, as a real abort is: the peer reads what was sent, then `PeerReset`, not the end of a finished stream. */
    override fun abort() {
        super<FakeTcpConnection>.abort()
        wire.leg.load()?.aborted()
    }

    override suspend fun localPort(): ConnectionPort = ConnectionPort.Known(Port(local))

    override suspend fun remotePort(): ConnectionPort = ConnectionPort.Known(Port(remote))
}

internal class Listener(
    val accepted: Channel<TcpEngine>,
    /** The places of the connections that wait in [accepted]. */
    val queue: AcceptQueue,
    /** What the server that bound runs with: each connection it accepts is made over it, with a memory seat of its own when its memory is observed. */
    val serving: TransportConfig,
)

/** A server of the [FakeNetwork]: the host that binds is the host a connect names. */
internal class NetServer(
    private val config: TransportConfig,
    private val net: FakeNetwork,
) : PlatformTcpListener {
    private var listener: Listener? = null
    private var host: String = ANONYMOUS_HOST
    private var at: Int = -1

    override suspend fun bind(
        at: BindTo,
        backlog: Backlog,
    ): Flow<TcpEngine> {
        val here = currentHost()
        val chosen =
            when (val wanted = at.port) {
                LocalPort.Ephemeral -> net.ephemeralPort()
                is LocalPort.At -> wanted.port.number
            }
        // A collector cancelled as it is given a connection never sees it: the client is told, as by a real listener.
        val made = Listener(Channel(Channel.UNLIMITED) { it.abort() }, AcceptQueue(net.system, backlog.asked()), config)
        if (!net.bound(here, chosen, made)) {
            throw TransportException(
                TransportFailure.Connect.Unclassified(Dialed.Target(DialTo.loopback(Port(chosen))), PlatformDetail.Text("address in use")),
            )
        }
        listener = made
        this.host = here
        this.at = chosen
        return made.accepted.receiveAsFlow().onEach { made.queue.left() }
    }

    override fun isListening(): Boolean = listener != null

    override fun port(): Port = if (at < 0) throw TcpException(TcpFailure.ListenerNotBound) else Port(at)

    override suspend fun close() {
        val made = listener ?: return
        listener = null
        net.unbound(host, at)
        made.queue.close()
        made.accepted.close()
    }
}
