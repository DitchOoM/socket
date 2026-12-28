package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.io.writeFully
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.LinkAddresses
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkState
import com.ditchoom.network.NetworkUse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.quiche.OwnedHalfCloseable
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.core.conn.Carried
import com.ditchoom.quic.quiche.core.testing.pathKeyOf
import com.ditchoom.quic.quiche.core.testing.testBinding
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.transport.network.DefaultRoute
import com.ditchoom.transport.network.RadioTerms
import com.ditchoom.transport.network.StandbyGrant
import com.ditchoom.transport.network.StandbyHold
import com.ditchoom.transport.network.StandbyNow
import com.ditchoom.transport.network.StandbyPace
import com.ditchoom.transport.network.StandbySource
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A standby link a test attaches and detaches by hand, counting the holds the connection takes and releases: what
 * Android's cellular standby is to the core.
 */
internal class ScriptedStandby(
    /** What the platform does once the last hold is released: on Android, cellular is torn down. */
    private val onRelease: () -> Unit = {},
) {
    private val state = MutableStateFlow<StandbyNow>(StandbyNow.Unattached)
    var holds = 0
        private set
    var releases = 0
        private set

    /** Runs at each hold taken, as the radio starts to attach. */
    var onHold: () -> Unit = {}

    /** What the user leaves of a radio before it is claimed. */
    var ahead: RadioTerms = RadioTerms.Said(NetworkUse.Home)

    /** The radio each hold was asked for, in order, and of each one released. */
    val asked = ArrayList<NetworkKind.Radio>()
    val released = ArrayList<NetworkKind.Radio>()

    /** How long each hold still held may wait for its network, in the order they were taken. */
    val waiting = ArrayList<ClaimWait>()

    val source =
        object : StandbySource.Holdable {
            override fun standing(): StandbyGrant = StandbyGrant.Granted

            override val pace = StandbyPace()

            override fun useAhead(radio: NetworkKind.Radio): RadioTerms = ahead

            override fun <R : NetworkKind.Radio> claim(
                beside: DefaultRoute.Bare,
                radio: R,
            ): StandbyHold<R> = take(radio, ClaimWait.Limited)

            override fun keep(beside: DefaultRoute.Bare): StandbyHold<NetworkKind.Cellular> =
                take(NetworkKind.Cellular, ClaimWait.WhileKept)

            private fun <R : NetworkKind.Radio> take(
                radio: R,
                waits: ClaimWait,
            ): StandbyHold<R> {
                holds++
                asked += radio
                waiting += waits
                onHold()
                return object : StandbyHold<R> {
                    override fun now(): StandbyNow = state.value

                    override val changes: Flow<StandbyNow> = state

                    override fun release() {
                        releases++
                        released += radio
                        waiting -= waits
                        onRelease()
                    }
                }
            }
        }

    /** The same radios on a platform that keeps none ready, as an iPhone's are. */
    val claimable: StandbySource.Claimable = object : StandbySource.Claimable by source {}

    fun detach() {
        state.value = StandbyNow.Unattached
    }

    fun attach(
        network: NetworkId = STANDBY_CELLULAR,
        use: NetworkUse = NetworkUse.Home,
    ) = attach(network, RadioTerms.Said(use))

    fun attach(
        network: NetworkId,
        terms: RadioTerms,
    ) {
        state.value = StandbyNow.Attached(network, testBinding(), terms)
    }
}

/** How a hold of a [ScriptedStandby] was asked for: for as long as the caller keeps the link, or for a while. */
internal enum class ClaimWait { WhileKept, Limited }

/** A monitor whose state and link addresses a test sets. */
internal class ScriptedMonitor(
    first: NetworkId,
) : NetworkMonitor {
    override val state = MutableStateFlow<NetworkState>(NetworkState.Routable(first, InternetAccess.Observed.Confirmed))
    override val linkAddresses = MutableStateFlow<LinkAddresses>(LinkAddresses.NotReported)
    override val observationCount = MutableStateFlow(0L)

    /** The platform reports its network once more, as it was. */
    fun saysTheSame() {
        observationCount.value++
    }

    fun names(network: NetworkId) {
        state.value = NetworkState.Routable(network, InternetAccess.Observed.Confirmed)
    }

    override fun close() = Unit
}

/** A pair whose client keeps [standby] and whose real network feed runs on the pair's virtual time. */
internal class StandbyRun(
    val pair: VirtualPair,
    val standby: ScriptedStandby,
) {
    val monitor = ScriptedMonitor(STANDBY_WIFI)
    var route: RouteSource = RouteSource.Resolved(LOCALHOST_ADDRESS)
    private var feed: Job = Job()
    private var echo: Job = Job()

    /** The server's side of the connection, once it accepted it. */
    val served = CompletableDeferred<CoreConnection>()

    /** The longest the app waited between two answers since it was last set to zero, in nanoseconds. */
    var longestWait = 0L
    private var answeredAt = 0L

    /** The client stops echoing: the connection is idle from now on. */
    fun stopEcho() = echo.cancel()

    val carried: Carried get() =
        pair.client.parts.carried
            .read()

    /** Second sockets asked pinned to the standby link, and on the default route. */
    val pinned: Int get() = pair.pins.count { it is SocketPin.Network }
    val unpinned: Int get() = pair.pins.count { it is SocketPin.Default }

    fun start(scope: CoroutineScope) {
        pair.unpinnedHost = pathKeyOf(LOCALHOST_ADDRESS, 0)
        feed =
            pair.client.scope.feedNetwork(
                monitor,
                ClientFeed(pair.client.connection, pair.client.parts),
                { route },
                OnMove.Migrate,
                monitor.heardSoFar(),
                scope.coroutineContext.minusKey(Job),
                pair.feedTimer,
            ) { host -> pathKeyOf(host, 0) }
    }

    /**
     * The server echoes each stream, and ends one that brought nothing for [serverWaits]; the client echoes one every [ECHO_EVERY], each
     * held until answered.
     */
    fun echoing(
        scope: CoroutineScope,
        serverWaits: Duration = 2.seconds,
    ): Job {
        // The server's side ends with the connection, by an exception: the test is not about how.
        scope.launch {
            runCatching {
                val server = pair.accept()
                served.complete(server)
                while (true) {
                    val stream = server.acceptStream()
                    scope.launch {
                        runCatching {
                            while (true) {
                                when (val read = stream.read(serverWaits).bufferOrNull()) {
                                    is ReadBuffer ->
                                        try {
                                            stream.writeFully(read, serverWaits)
                                        } finally {
                                            read.freeIfNeeded()
                                        }
                                    else -> break
                                }
                            }
                            (stream as OwnedHalfCloseable).finishWriting()
                        }
                    }
                }
            }
        }
        echo =
            scope.launch {
                while (true) {
                    runCatching { echo() }
                    pair.feedTimer.until(pair.feedTimer.now() + ECHO_EVERY_NANOS)
                }
            }
        return echo
    }

    private suspend fun echo() {
        val stream = pair.client.connection.openStream()
        stream.writeAvailableAndFree(payload(), 1.seconds)
        (stream as OwnedHalfCloseable).finishWriting()
        while (true) {
            when (val read = stream.read(2.seconds).bufferOrNull()) {
                is ReadBuffer -> {
                    read.freeIfNeeded()
                    longestWait = maxOf(longestWait, pair.now() - answeredAt)
                    answeredAt = pair.now()
                }
                else -> return
            }
        }
    }

    /** Runs until the standby link carries the connection, the default route dark. */
    suspend fun onStandby() {
        pair.defaultDark = true
        val until = pair.now() + 30.seconds.inWholeNanoseconds
        while (carried.pin !is SocketPin.Network) {
            if (pair.now() > until) {
                throw AssertionError(
                    "never on the standby link: pins ${pair.pins}, news ${pair.client.parts.news.told().silences} " +
                        "${pair.client.parts.news.read()}, sockets ${pair.clientSockets}, end ${pair.client.connection.end()}",
                )
            }
            pair.runFor(100.milliseconds)
        }
    }

    /** Runs until the default route carries the connection again, the default route answering. */
    suspend fun returned() {
        pair.defaultDark = false
        val until = pair.now() + 30.seconds.inWholeNanoseconds
        while (carried.pin !is SocketPin.Default) {
            if (pair.now() > until) {
                val marks = ArrayList<String>()
                var done = false
                kotlinx.coroutines.coroutineScope {
                    launch {
                        pair.client.connection.dumpFlight(
                            com.ditchoom.trace.TraceSink {
                                if (it is com.ditchoom.trace.TraceEvent.PathState) {
                                    marks +=
                                        "${it.phase}@${it.at.inWholeMilliseconds}:${it.local.fold(known = { address ->
                                            address.port.number
                                        }, unknown = { 0 })}"
                                }
                            },
                        )
                        done = true
                    }
                    pair.runUntil { done }
                }
                throw AssertionError(
                    "never back on the default route at ${pair.now() / 1_000_000} ms: $marks, pins ${pair.pins}, " +
                        "sockets ${pair.clientSockets}, closed ${pair.secondsClosed}, spare ids ${pair.clientSpareIds()}, " +
                        "end ${pair.client.connection.end()}",
                )
            }
            pair.runFor(100.milliseconds)
        }
    }

    fun stop() = feed.cancel()

    private fun payload(): PlatformBuffer =
        BufferPool.io.allocate(PAYLOAD.bytes).apply {
            repeat(PAYLOAD) { writeByte(it.toByte()) }
            resetForRead()
        }

    companion object {
        const val PAYLOAD = 200
        const val ECHO_EVERY_NANOS = 250_000_000L
        val ECHO_PAUSE = 250.milliseconds
    }
}

/** Runs [body] on a pair whose client keeps a scripted standby link, its feed and echo running. */
internal fun standbyRun(
    options: QuicOptions = STANDBY_OPTIONS,
    attached: Boolean = true,
    standby: ScriptedStandby = ScriptedStandby(),
    clientApi: (QuicheApi) -> QuicheApi = { it },
    source: StandbySource.Claimable = standby.source,
    serverWaits: Duration = 2.seconds,
    body: suspend CoroutineScope.(StandbyRun) -> Unit,
) {
    if (attached) standby.attach()
    VirtualPair.with(options, standby = source, clientApi = clientApi) { pair ->
        val run = StandbyRun(pair, standby)
        run.start(this)
        val echo = run.echoing(this, serverWaits)
        try {
            body(run)
        } finally {
            echo.cancel()
            run.stop()
        }
    }
}

internal val STANDBY_WIFI = NetworkId.Link(NetworkKind.Wifi, 1L)
internal val STANDBY_CELLULAR = NetworkId.Link(NetworkKind.Cellular, 2L)
internal val STANDBY_ETHERNET = NetworkId.Link(NetworkKind.Ethernet, 3L)
internal const val LOCALHOST_ADDRESS = "127.0.0.1"

internal val STANDBY_OPTIONS =
    QuicOptions.Default
        .withApplicationProtocols(listOf(ApplicationProtocol("test")))
        .withCertificateCheck(CertificateCheck.Skipped)
        .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
        .withPmtuDiscovery(PmtuDiscovery.Off)
        .withStandbyLink(com.ditchoom.network.StandbyLink.KeepCellularReady)

internal val ANY_V4 = PathKey(family = 4, port = 0, hi = 0L, lo = 0L)
