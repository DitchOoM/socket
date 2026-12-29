@file:OptIn(
    ExperimentalCoroutinesApi::class,
    ExperimentalAtomicApi::class,
    InternalSocketApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.EngineApi::class,
)

package com.ditchoom.testkit.net

import com.ditchoom.address.AroundVpn
import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LocalStall
import com.ditchoom.io.testkit.edge.HostSystem
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.MonitorCapability
import com.ditchoom.network.MonitorMechanism
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkMonitorScript
import com.ditchoom.network.NetworkState
import com.ditchoom.network.ReachResolution
import com.ditchoom.network.ScriptedNetworkMonitor
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.Disclosure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.testkit.orders.World
import com.ditchoom.tcp.NetworkTime
import com.ditchoom.tcp.PlatformTcpListener
import com.ditchoom.tcp.SocketNetwork
import com.ditchoom.tcp.TcpClientConnection
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.forAccepted
import com.ditchoom.testkit.fault.FaultSchedule
import com.ditchoom.testkit.flight.FailureReplays
import com.ditchoom.testkit.virtualClocks
import com.ditchoom.transport.AttemptVerdict
import com.ditchoom.transport.BesideDefault
import com.ditchoom.transport.ConnectPacing
import com.ditchoom.transport.DialRoute
import com.ditchoom.transport.DialTransport
import com.ditchoom.transport.Dialing
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.NetworkEnd
import com.ditchoom.transport.NetworkHere
import com.ditchoom.transport.NetworkStands
import com.ditchoom.transport.NetworksHere
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.Resolution
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.admitWithin
import com.ditchoom.transport.beside
import com.ditchoom.transport.connectRace
import com.ditchoom.transport.endpointsOf
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import com.ditchoom.address.Dial as DialTo

/**
 * A whole network in one test: an app's client and its server run together with no real sockets and no wall-clock waits,
 * on the virtual clock of the [TestScope] that made it. Open the app's connections and servers on it with its own `connectTcp` and `bindTcp`
 * (`net.connectTcp(...)`, `net.bindTcp(...)`), or hand it to the app's own code as the network it takes.
 *
 * ```
 * @Test fun clientRidesOutAWifiDrop() = runTest {
 *     val net = FakeNetwork(this)
 *     net.host("chat.test") { launch { ChatServer(net).serve(7000) } }
 *     net.path(oneWay = 40.milliseconds, faults = FaultSchedule { dropEvery(n = 20) })
 *     val client = ChatClient(net, "chat.test", 7000).also { launch { it.run() } }
 *     net.offline()                 // links end Lost(NetworkGone), the monitor says Offline
 *     advanceTimeBy(30.seconds)
 *     net.online()                  // the monitor says Routable again; the client dials again
 * }
 * ```
 *
 * The network's own work (crossings in flight, hosts) runs in the test's `backgroundScope`, so it ends with the test and is
 * driven by `advanceTimeBy` and `runCurrent`, never by `advanceUntilIdle`, which waits for nothing in the background: it returns while bytes
 * are still on their way. Best is to await the event itself (`CompletableDeferred.await()`): the test then runs the network until it comes.
 *
 * Every machine is a [host]: the code it starts, and the servers that code binds, answer to its name. A connect from a
 * coroutine started by no host comes from an anonymous client. What a link does is the [path]: the one-way delay of a
 * crossing and a [FaultSchedule] read as the network a real stream shows its app. TCP loss shows as delay: a dropped
 * run is retransmitted after a timeout and everything behind it waits (head-of-line), so bytes never go missing and
 * never arrive out of order; duplicates and corruption are caught by TCP's own checks and do not show. A schedule's
 * `resetAfter` resets the link. The network's state is the [monitor]'s, and its moves are the calls [offline],
 * [online], [changeNetwork], [partition] and [heal]. Dialing faults are [refuse], [noAnswer], [unknown], [untrusted].
 *
 * Where systems differ, the hosts do as [system] does: `FakeNetwork(this, HostSystem.Windows)` runs a test under what is known of Windows
 * ([NetworkEdge]).
 *
 * TLS is not simulated: a config's TLS settings are accepted and the bytes are plaintext. Datagram sockets, for QUIC
 * and UDP, cross the same path ([udp]).
 *
 * Everything the network and its hosts do runs on `dispatcher`, one of the test's own: the one a `cancelledAtEveryStep` world is given, there.
 */
class FakeNetwork private constructor(
    private val runsOn: RunsOn,
    /** The system whose behaviour the hosts have where systems differ ([NetworkEdge]). */
    val system: HostSystem,
    internal val dispatcher: CoroutineDispatcher,
) : SocketNetwork {
    constructor(
        test: TestScope,
        system: HostSystem = HostSystem.Linux,
        dispatcher: CoroutineDispatcher = StandardTestDispatcher(test.testScheduler),
    ) : this(RunsOn.Test(test), system, dispatcher)

    /**
     * The network of a [world] whose events `everyOrder` runs in every order: each crossing, each turn of a host's code and each timer is one
     * of its events, on [turns], the world's own dispatcher (`world.turns()`), and time passes when the world says. Nothing of it waits for a test.
     */
    @ExperimentalSansIoApi
    constructor(
        world: World,
        turns: CoroutineDispatcher,
        system: HostSystem = HostSystem.Linux,
    ) : this(RunsOn.OrderedWorld(world), system, turns)

    /** Whose time and job the network has. */
    private sealed interface RunsOn {
        val context: CoroutineContext
        val clocks: Clocks

        fun now(): Duration

        /** What [host] started runs to its first wait. */
        fun started()

        fun sockets(core: SocketNetwork): SocketNetwork

        class Test(
            private val test: TestScope,
        ) : RunsOn {
            override val context: CoroutineContext get() = test.backgroundScope.coroutineContext
            override val clocks: Clocks = test.testScheduler.virtualClocks()

            override fun now(): Duration = test.testScheduler.currentTime.milliseconds

            override fun started() = test.testScheduler.runCurrent()

            override fun sockets(core: SocketNetwork): SocketNetwork = FailureReplays.wrap(core)
        }

        class OrderedWorld(
            private val world: World,
        ) : RunsOn {
            override val context: CoroutineContext = SupervisorJob()
            override val clocks: Clocks =
                Clocks(
                    world.clock,
                    object : kotlin.time.Clock {
                        override fun now(): kotlin.time.Instant = kotlin.time.Instant.fromEpochMilliseconds(0) + this@OrderedWorld.now()
                    },
                )

            override fun now(): Duration =
                world.clock
                    .now()
                    .raw.nanoseconds

            override fun started() = Unit

            // A failure prints its order, which is the replay: the recordings of every order that held would only be kept for nothing.
            override fun sockets(core: SocketNetwork): SocketNetwork = core
        }
    }

    internal val scope: CoroutineScope = CoroutineScope(runsOn.context + dispatcher + SupervisorJob(runsOn.context[Job]))

    private val scripted =
        ScriptedNetworkMonitor(
            NetworkMonitorScript.steady(
                state = NetworkState.Routable(NetworkId.Link(NetworkKind.Wifi, 1), InternetAccess.Unobserved),
                capability = MonitorCapability(MonitorMechanism.PlatformSignalled, ReachResolution.RouteOnly),
            ),
        )

    /** What the network is, as an app's own network monitor sees it: [offline], [online] and [changeNetwork] move it. */
    val monitor: NetworkMonitor get() = scripted

    private val route = AtomicReference<Path>(Path.Default)
    private val hosts = AtomicReference<Map<String, String>>(emptyMap())
    private val faults = AtomicReference<Dial>(Dial.None)
    private val attempts = AtomicReference<Map<String, Int>>(emptyMap())
    private val linksUp = AtomicReference<List<Link>>(emptyList())
    private val socketsMade = AtomicReference<List<NetSocket>>(emptyList())
    private val ports = AtomicReference<Map<Address, Listener>>(emptyMap())
    private val nextEphemeral = AtomicInt(FIRST_EPHEMERAL)
    private val held = MutableStateFlow(false)
    private val attached = MutableStateFlow<List<NetworkHere>>(emptyList())
    private val dialledOver = AtomicReference<List<NetworkHere>>(emptyList())
    private var generation = 1L
    internal val datagrams = DatagramFabric(this)

    /** The network's time: the test's virtual clocks, which every socket it makes measures its deadlines on. */
    @OptIn(InternalIoApi::class)
    internal val clocks: Clocks = runsOn.clocks

    private val time: NetworkTime = NetworkTime.Simulated(clocks, dispatcher)

    internal fun now(): Duration = runsOn.now()

    internal fun path(): Path = route.load()

    /** Everything an interrupted crossing waits for: the partition ending. */
    internal suspend fun awaitConnected() {
        if (held.value) held.first { !it }
    }

    internal val isPartitioned: Boolean get() = held.value

    /**
     * Starts a machine named [name]: [start] runs on it, and what it launches keeps its name, so a server it binds is
     * reachable as [name]. What [start] launches runs up to its first wait before this returns.
     */
    fun host(
        name: String,
        start: CoroutineScope.() -> Unit,
    ) {
        register(name)
        CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]) + HostName(name)).start()
        runsOn.started()
    }

    /** From now every crossing takes [oneWay] and is impaired by [faults]. Links already up read it from their next crossing. */
    fun path(
        oneWay: Duration = Duration.ZERO,
        faults: FaultSchedule = FaultSchedule.CLEAN,
    ) {
        route.store(Path(oneWay, faults))
    }

    /** No network: the [monitor] says [NetworkState.Offline], and every link ends `Lost(NetworkGone)`. */
    fun offline() {
        scripted.set(NetworkState.Offline)
        severAll()
    }

    /** The network is back, the one it was before [changeNetwork] last moved it; links that ended stay ended. */
    fun online() {
        scripted.set(routable())
    }

    /**
     * The device moves to another network (Wi-Fi to cellular): the [monitor] names a new one, and every link ends
     * `Lost(NetworkGone)`, since a stream cannot outlive its address.
     */
    fun changeNetwork() = changeNetwork(NetworkKind.Wifi)

    /** As [changeNetwork], to a network of [kind]: Wi-Fi to cellular is `changeNetwork(NetworkKind.Cellular)`. */
    fun changeNetwork(kind: NetworkKind) {
        generation++
        scripted.set(routable(kind))
        severAll()
    }

    /**
     * The [monitor] tells [state] now, and nothing else happens: no stream ends, no path changes. An operating system's network signal is
     * a hint (it may be late or wrong), so what a recorded network change plays is this: a session waiting to dial again dials sooner, a
     * connection that is open stays open until its own end.
     *
     * @throws IllegalArgumentException when the monitor's capability (route only) could not have produced [state].
     */
    fun announce(state: NetworkState) = scripted.set(state)

    /** The device is on [first], its default network, and on [others] at once: what a dial with a choice of networks picks from. */
    fun networks(
        first: NetworkHere,
        vararg others: NetworkHere,
    ) {
        attached.value = listOf(first, *others)
    }

    /** The device leaves [network], one of [networks]: the streams that go over it end `Lost(NetworkGone)`, the others stay. */
    fun leaves(network: NetworkHere) {
        attached.update { it - network }
        for (link in linksUp.load()) if (link.goesOver(network)) link.sever(LossKind.NetworkGone)
    }

    /** How many dials went out over [network]. */
    fun dialsOver(network: NetworkHere): Int = dialledOver.load().count { it == network }

    /** Nothing crosses until [heal]: bytes held on a stream wait (a real stream retransmits), datagrams are lost, connects wait out their timeout. The monitor still says online. */
    fun partition() {
        held.value = true
    }

    /** Crossings go on; what a stream held is delivered. */
    fun heal() {
        held.value = false
    }

    /** Connects to [host]:[port] are refused. */
    fun refuse(
        host: String,
        port: Int,
    ) = update(faults) { it.refusing(host, port) }

    /** Connects to [host] get no answer: the connect timeout passes, in virtual time. */
    fun noAnswer(host: String) = update(faults) { it.silencing(host) }

    /** The name [host] does not resolve. */
    fun unknown(host: String) = update(faults) { it.hiding(host) }

    /** The certificate of [host] is not trusted: a connect there fails its handshake. */
    fun untrusted(host: String) = update(faults) { it.distrusting(host) }

    /** Undoes [refuse], [noAnswer], [unknown] and [untrusted] for [host]. */
    fun restore(host: String) = update(faults) { it.restoring(host) }

    /** The IPv4 address of [host], a stable literal made when the host first appeared: what datagram code that wants an address dials. */
    fun addressOf(host: String): String = hosts.load()[host] ?: throw NoSuchElementException("no host $host on the fake network")

    /** How many connects to [host] were attempted, whatever became of them. */
    fun dials(host: String): Int = attempts.load()[host] ?: 0

    /** How many datagrams were sent over [udp] ports, and how many of those the network lost (faults, partition, offline). */
    val datagramsSent: Int get() = datagrams.sent.load()

    val datagramsLost: Int get() = datagrams.lost.load()

    /** How many streams are up now: neither lost nor reset, and closed by neither end. One nobody holds any more is a leak a test finds here. */
    val liveLinks: Int get() = linksUp.load().count { it.isLive }

    /**
     * How many of the sockets this network made were closed more than once. A second `close` is harmless to a socket, so nothing fails
     * on it: it shows that two owners each thought the socket theirs, which a test finds here.
     */
    val closedTwice: Int get() = socketsMade.load().count { it.closedTwice }

    internal fun made(socket: NetSocket) = update(socketsMade) { it + socket }

    /** Binds a datagram socket on [host], at [port] or, for 0, an ephemeral one. */
    fun udp(
        host: String,
        port: Int = 0,
    ): FakeDatagramPort {
        register(host)
        return datagrams.bind(host, port)
    }

    /** The sockets of this network as they are, before any recording of a failed test's replay. */
    private val core: SocketNetwork =
        object : SocketNetwork {
            override fun allocateClient(
                config: TcpConfig,
                route: DialRoute,
            ): TcpClientConnection = NetSocket(config.transport, this@FakeNetwork, route)

            override fun networksHere(): NetworksHere = this@FakeNetwork.networksHere()

            override fun stands(
                route: DialRoute.Over,
                around: AroundVpn,
            ) = this@FakeNetwork.stands(route, around)

            override suspend fun ended(
                route: DialRoute.Over,
                around: AroundVpn,
            ) = this@FakeNetwork.ended(route, around)

            override fun allocateServer(config: TcpConfig): PlatformTcpListener = NetServer(config.transport, this@FakeNetwork)

            override fun disclosure(chosen: Disclosure): Disclosure = Disclosure.Everything

            override fun time(): NetworkTime = time
        }

    /**
     * What every socket of this network is made through: [core] itself, or, while a test is kept by a runner, a recording of both ends
     * of every connection that is written as the test's replay file if it fails (`FailureReplays`); nothing for a test nobody keeps.
     */
    private val sockets: SocketNetwork = runsOn.sockets(core)

    override fun allocateClient(
        config: TcpConfig,
        route: DialRoute,
    ): TcpClientConnection = sockets.allocateClient(config, route)

    override fun stands(
        route: DialRoute.Over,
        around: AroundVpn,
    ): NetworkStands = standing(attached.value, route, around)

    override suspend fun ended(
        route: DialRoute.Over,
        around: AroundVpn,
    ): NetworkEnd = (attached.map { standing(it, route, around) }.first { it is NetworkStands.Ended } as NetworkStands.Ended).why

    private fun standing(
        networks: List<NetworkHere>,
        route: DialRoute.Over,
        around: AroundVpn,
    ): NetworkStands {
        val default = networks.firstOrNull()
        return when {
            route.network !in networks -> NetworkStands.Ended(NetworkEnd.Gone)
            default != route.network && default != null && around.beside(default.asDefault) is BesideDefault.No ->
                NetworkStands.Ended(NetworkEnd.BesideVpn)
            else -> NetworkStands.Yet
        }
    }

    override fun networksHere(): NetworksHere =
        if (monitor.state.value is NetworkState.Up) NetworksHere.Told(attached.value) else NetworksHere.Told(emptyList())

    override fun disclosure(chosen: Disclosure): Disclosure = Disclosure.Everything

    /**
     * [base] reading this network's clocks and running its owners' ending work on its dispatcher: the config of code that is given a
     * connection this network made (an accepted one's `transport(config)`). Connects, binds and transports opened on the network
     * already take both, so an app's own config needs no more.
     */
    fun config(base: TransportConfig = TransportConfig.Default): TransportConfig = base.withClocks(clocks).withEndWork(dispatcher)

    /** The test's virtual clocks and the dispatcher its scheduler steps: everything made through this network runs on them. */
    override fun time(): NetworkTime = time

    override fun allocateServer(config: TcpConfig): PlatformTcpListener = sockets.allocateServer(config)

    /**
     * One connect from the host named [from] to [to], with the timeout of [config]. A config with a dial check is asked as a real dial
     * asks it: about a literal as it is, else about each address its [NameResolution.Via] resolver gives, or about the host's
     * [addressOf] when it has none. Whichever address is allowed, the host reached is the one [to] names.
     */
    internal suspend fun dial(
        client: NetSocket,
        from: String,
        to: DialTo,
        config: TransportConfig,
    ) {
        if (config.dialing is Dialing.Unchecked) return dialAllowed(client, from, to, config)
        val resolution =
            when (val chosen = config.nameResolution) {
                NameResolution.Platform -> NameResolution.Via(::resolveHere)
                is NameResolution.Via -> chosen
            }
        connectRace(
            candidates = config.withNameResolution(resolution).endpointsOf(to),
            dialedOf = { Dialed.Endpoint(it, to) },
            // One attempt at a time: [client] is the one socket every attempt of this connect would fill.
            pacing = ConnectPacing.Sequential,
            verdict = AttemptVerdict::of,
            close = { },
        ) { candidate ->
            config.admitWithin(candidate, to, DialTransport.Stream)
            dialAllowed(client, from, to, config)
        }
    }

    private suspend fun resolveHere(name: Host.Name): Resolution =
        when (val address = hosts.load()[name.certificateHost]) {
            null -> Resolution.NoAddress(name)
            else -> Resolution.Resolved(listOf(IpAddress(address)))
        }

    private suspend fun dialAllowed(
        client: NetSocket,
        from: String,
        to: DialTo,
        config: TransportConfig,
    ) {
        val host = to.identity.certificateHost
        val port = to.primaryPort.number
        val dialed = Dialed.Target(to)
        update(attempts) { it + (host to ((it[host] ?: 0) + 1)) }
        when (val route = client.route) {
            DialRoute.OfTheSystem -> Unit
            is DialRoute.Over -> update(dialledOver) { it + route.network }
        }
        val dialing = faults.load()
        // A null of its own, not withTimeout's cancellation: a connect that outlasts its limit is a failure by its type, as the engines' is.
        withTimeoutOrNull(config.connectTimeout) {
            if (monitor.state.value !is NetworkState.Up) {
                throw TransportException(
                    TransportFailure.Connect.NetworkUnreachable(dialed, PlatformDetail.Text("The fake network is offline.")),
                )
            }
            if (host !in hosts.load().keys || dialing.hides(host)) {
                throw when (val name = to.identity) {
                    is Host.Name -> TransportException(TransportFailure.UnknownHost.NoAddress(name))
                    is Host.Literal ->
                        TransportException(
                            TransportFailure.Connect.HostUnreachable(dialed, PlatformDetail.Text("$host is no host of the fake network.")),
                        )
                }
            }
            if (dialing.silences(host)) awaitForever()
            awaitConnected()
            val oneWay = path().oneWay
            if (oneWay > Duration.ZERO) delay(oneWay * 2)
            val listener = ports.load()[Address(host, port)]
            if (listener == null || dialing.refuses(host, port)) throw TransportException(TransportFailure.Connect.Refused(dialed))
            if (dialing.distrusts(host)) {
                throw TransportException(
                    TlsFault.CertificateInvalid(PlatformDetail.Text("The certificate of $host is not trusted.")),
                    null,
                )
            }
            when (listener.queue.place()) {
                Place.Taken -> Unit
                Place.Resets -> throw TransportException(TransportFailure.Closed.ConnectionReset())
                Place.Refuses -> throw TransportException(TransportFailure.Connect.Refused(dialed))
            }
            val server = NetSocket(TcpConfig.server(listener.serving).forAccepted().transport, this@FakeNetwork, DialRoute.OfTheSystem)
            val link = Link(this@FakeNetwork, client, server, from, host)
            update(linksUp) { it + link }
            client.local = nextEphemeral.fetchAndIncrement()
            client.remote = port
            server.local = port
            server.remote = client.local
            server.connected()
            listener.accepted.trySend(server)
        } ?: throw TransportException(TransportFailure.Timeout.Connect(config.connectTimeout, dialed, LocalStall.Unsupported))
    }

    internal fun bound(
        host: String,
        port: Int,
        listener: Listener,
    ): Boolean {
        while (true) {
            val was = ports.load()
            if (Address(host, port) in was) return false
            if (ports.compareAndSet(was, was + (Address(host, port) to listener))) return true
        }
    }

    internal fun unbound(
        host: String,
        port: Int,
    ) = update(ports) { it - Address(host, port) }

    internal fun ephemeralPort(): Int = nextEphemeral.fetchAndIncrement()

    private fun register(name: String) {
        while (true) {
            val was = hosts.load()
            if (name in was) return
            if (hosts.compareAndSet(was, was + (name to "10.20.0.${was.size + 1}"))) return
        }
    }

    internal fun nameOf(hostOrAddress: String): String =
        if (hostOrAddress in
            hosts.load()
        ) {
            hostOrAddress
        } else {
            hosts
                .load()
                .entries
                .firstOrNull { it.value == hostOrAddress }
                ?.key ?: hostOrAddress
        }

    private fun severAll() {
        for (link in linksUp.load()) link.sever(LossKind.NetworkGone)
        update(linksUp) { it.filter { l -> l.isLive } }
    }

    private fun routable(kind: NetworkKind = NetworkKind.Wifi): NetworkState =
        NetworkState.Routable(NetworkId.Link(kind, generation), InternetAccess.Unobserved)

    internal companion object {
        const val FIRST_EPHEMERAL = 49_152
    }
}

/** The machine a coroutine runs on; sockets it makes answer to this name. */
internal class HostName(
    val name: String,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<HostName>

    override fun toString(): String = "HostName($name)"
}

internal suspend fun currentHost(): String = currentCoroutineContext()[HostName]?.name ?: ANONYMOUS_HOST

internal const val ANONYMOUS_HOST = "anonymous"

/** What a crossing takes and what is done to it. */
internal class Path(
    val oneWay: Duration,
    val faults: FaultSchedule,
) {
    /** What a stream waits for a dropped run: a retransmission timeout, never less than 200 ms or two round trips. */
    val retransmit: Duration get() = maxOf(MIN_RETRANSMIT, oneWay * 4)

    companion object {
        val Default = Path(Duration.ZERO, FaultSchedule.CLEAN)
        private val MIN_RETRANSMIT = 200.milliseconds
    }
}

internal class Address(
    val host: String,
    val port: Int,
) {
    override fun equals(other: Any?): Boolean = other is Address && host == other.host && port == other.port

    override fun hashCode(): Int = 31 * host.hashCode() + port

    override fun toString(): String = "$host:$port"
}

/** The faults a dial meets. */
internal class Dial private constructor(
    private val refused: Set<Address>,
    private val silent: Set<String>,
    private val hidden: Set<String>,
    private val distrusted: Set<String>,
) {
    fun refusing(
        host: String,
        port: Int,
    ) = Dial(refused + Address(host, port), silent, hidden, distrusted)

    fun silencing(host: String) = Dial(refused, silent + host, hidden, distrusted)

    fun hiding(host: String) = Dial(refused, silent, hidden + host, distrusted)

    fun distrusting(host: String) = Dial(refused, silent, hidden, distrusted + host)

    fun restoring(host: String) = Dial(refused.filterTo(HashSet()) { it.host != host }, silent - host, hidden - host, distrusted - host)

    fun refuses(
        host: String,
        port: Int,
    ) = Address(host, port) in refused

    fun silences(host: String) = host in silent

    fun hides(host: String) = host in hidden

    fun distrusts(host: String) = host in distrusted

    companion object {
        val None = Dial(emptySet(), emptySet(), emptySet(), emptySet())
    }
}

private suspend fun awaitForever() {
    kotlinx.coroutines.awaitCancellation()
}

internal inline fun <T> update(
    cell: AtomicReference<T>,
    change: (T) -> T,
) {
    while (true) {
        val was = cell.load()
        if (cell.compareAndSet(was, change(was))) return
    }
}
