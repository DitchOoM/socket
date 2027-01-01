package com.ditchoom.transport

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.AroundVpn
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Clocks
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.SendBudget
import com.ditchoom.io.chunk.forManyThreads
import com.ditchoom.io.sleepUntilOrRung
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Disclosure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LimitOutOfRange
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Observation
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.Redial
import com.ditchoom.sansio.Selection
import com.ditchoom.sansio.ShowsSecrets
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.call.Interceptor
import com.ditchoom.sansio.call.Interceptors
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The single, immutable, injected-once configuration of a connection. Start from [Default] and change what differs with
 * `with…`; every knob a connection reads lives here, never on a global or a per-call default:
 *
 * ```kotlin
 * val config = TransportConfig.Default.withConnectTimeout(5.seconds)
 * connectTcp(Dial("example.com", 443), TlsConfig.Default, config = config) { write { writeText("hi") } }
 * ```
 *
 * - [bufferFactory]: how read buffers are allocated (platform-aware default; see [withBufferFactory] before you pass one).
 * - [readPolicy] / [writePolicy]: the deadline policy of the connection's reads and writes. Both default to
 *   [Deadline.UntilClosed]: a plain connection waits for its peer without a limit, because how long silence is
 *   acceptable is the protocol's to say (a request's head, a keep-alive, a ping), not the transport's. For a peer that has
 *   gone without a word, use TCP keep-alive or the protocol's ping; for a read that must end, set a [Deadline.Within] here
 *   or on the call. A protocol that needs a wait of its own (HTTP/3's SETTINGS, a request's first bytes) states it itself and
 *   takes the shorter of it and [readPolicy]. A stalled write is TCP flow control and suspends; only an opt-in
 *   [Deadline.Within] fails, and destructively (RFC_WRITE_TIMEOUT_CONTRACT.md).
 * - [connectTimeout]: bound on the connect handshake itself, per address attempted, and before it on the name's resolution. Over QUIC it is the whole
 *   connect, from the name's resolution through every address tried; `QuicOptions.handshakePolicy` is the other limit there, of one
 *   connection's handshake, and holds on a server too. On Apple also on a TCP bind whose
 *   listener waits for a network: with [Duration.INFINITE] such a bind waits until there is one, or until it is cancelled.
 *   There the system also has it to make a TLS identity of a client or a server, before the dial or the listener begins.
 * - [nameResolution]: how a connect turns a name into addresses ([NameResolution]): the platform's way by default, or a
 *   caller's [HostResolver] whose candidates are tried in order on every platform.
 * - [connectPacing]: how attempts across those addresses are paced ([ConnectPacing]): RFC 8305 §5 staggered by default.
 *   Apple's [NameResolution.Platform] TCP path hands one endpoint to the platform's own race and ignores it.
 * - [dialCheck]: which addresses a connect may dial ([DialCheck], [withDialCheck]): any by default.
 * - [io]: platform I/O knobs ([IoTuning]). TCP's own (its options, its TLS, its test network) are typed parameters of `connectTcp` and `bindTcp`.
 * - [heldBytes]: the most bytes a sans-io session's connection holds read and not yet released; past it the connection
 *   stops reading, so a slow consumer holds the peer back at this bound. What a consumer keeps past its read (`retain()`, `retainAll`) is its
 *   own to bound and does not count: up to half as much again is kept as it came, the rest is copied. 64 MiB by default. An HTTP/2 connection is
 *   bounded by its windows instead, which come to more for a client and to less for a server, unless this is set to another value.
 * - [maxFrameBytes]: the most unread bytes a read keeps, and the largest message `receive` takes, unless the call names its
 *   own bound. 4 MiB by default. Separate from [heldBytes], which holds a sans-io session back.
 * - [observing]: who is told what its connections do, and what a recorder keeps, by layers and levels ([observe]);
 *   [slowStep]: when a dispatcher step is reported held.
 * - [workers]: where a server runs the app's handlers ([withWorkers]): `Dispatchers.Default` by default.
 * - [redialHints]: what a session's transport hears while it waits to dial again ([RedialHints]); `transport`'s
 *   `withNetworkMonitor()` sets it, and with it the monitor a QUIC connection watches. A one-off connect never reads it.
 */
@OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)
class TransportConfig private constructor(
    val bufferFactory: BufferFactory,
    val readPolicy: Deadline,
    val writePolicy: Deadline,
    private val connect: ConnectChoice,
    val io: IoTuning,
    val nameResolution: NameResolution,
    val connectPacing: ConnectPacing,
    val heldBytes: ByteCount,
    @property:ExperimentalSansIoApi
    val redialHints: RedialHints,
    val maxFrameBytes: ByteCount,
    /** What each [observe] call asked for, in the order called; empty by default. */
    @property:ExperimentalSansIoApi
    val observing: List<Observation>,
    /** The routes of [observing], made once per [observe]: what connections offer their facts to. */
    @property:InternalSocketApi
    val watch: Watch,
    /** What the facts this config's connections tell show ([withSecretsShown], [withShownQuery]): a real network hides credentials. */
    @property:ExperimentalSansIoApi
    val disclosure: Disclosure,
    /** When a dispatcher step counts as held and is reported as [StepHeld]; [SlowStep.Over] 100 ms by default. */
    val slowStep: SlowStep,
    /** What a server bound with this config does about the process's open-file limit ([withDescriptorLimit]). */
    val descriptorLimit: DescriptorLimitPolicy,
    /** The clocks every deadline, age and expiry of what this config makes is read on ([withClocks]); the process's by default. */
    @property:InternalIoApi
    val clocks: Clocks,
    /**
     * Where an owner's ending work runs (the graceful ends, the limits, a drain's spread): `Dispatchers.IO` by default, off the
     * caller's thread. A simulation gives it the dispatcher its test drives, as it gives [clocks] the virtual time ([withEndWork]).
     */
    @property:InternalIoApi
    val endWork: CoroutineDispatcher,
    /** Where a server runs the app's handlers ([withWorkers]); `Dispatchers.Default` by default. */
    val workers: CoroutineDispatcher,
    /** How much a connection may owe its peer from `write(value, codec)` before a writer waits ([withSendBudget]). */
    @property:InternalIoApi
    val sendBudget: SendBudget,
    /** The interceptors [withInterceptor] added, outermost first; empty by default. */
    @property:ExperimentalSansIoApi
    val interceptors: List<Interceptor>,
    /** Whether connects ask [dialCheck], as the engines read it. */
    @property:InternalSocketApi
    val dialing: Dialing,
    /** Which networks this config's connections may use, and who tells them; every one by default, and nobody is asked. */
    @property:InternalSocketApi
    val networkChoice: NetworkChoice,
    /** Whether the app chose [withAroundVpn], and what. */
    private val aroundVpn: AroundVpnChoice,
    /** When a connection moves into a VPN that came up beside it (`withIntoVpn`), read where the device's networks are known. */
    @property:InternalSocketApi
    val movesIntoVpn: MovesIntoVpn,
    /** What this config's opens give back (see [Releases]): one for the config, or the owner's own when a [ConnectionScope] holds it. */
    @property:InternalSocketApi
    val releases: Releases,
) {
    /** Which networks this config's connections may use (`withNetworks`); all of them by default. */
    @InternalSocketApi
    val networks: AllowedNetworks get() = networkChoice.allowed

    /** What is asked about every address right before it is dialled ([withDialCheck]); [DialCheck.None] by default. */
    val dialCheck: DialCheck
        get() =
            when (val how = dialing) {
                Dialing.Unchecked -> DialCheck.None
                is Dialing.Checked -> how.check
            }

    /** [interceptors] as the chain every dial, stream open, session open and request runs through; [Interceptors.None] when there are none. */
    @InternalSocketApi
    val interceptorChain: Interceptors =
        if (interceptors.isEmpty()) Interceptors.None else Interceptors.of(interceptors[0], *interceptors.drop(1).toTypedArray())

    private fun with(
        bufferFactory: BufferFactory = this.bufferFactory,
        readPolicy: Deadline = this.readPolicy,
        writePolicy: Deadline = this.writePolicy,
        connect: ConnectChoice = this.connect,
        io: IoTuning = this.io,
        nameResolution: NameResolution = this.nameResolution,
        connectPacing: ConnectPacing = this.connectPacing,
        heldBytes: ByteCount = this.heldBytes,
        redialHints: RedialHints = this.redialHints,
        maxFrameBytes: ByteCount = this.maxFrameBytes,
        observing: List<Observation> = this.observing,
        watch: Watch = this.watch,
        disclosure: Disclosure = this.disclosure,
        slowStep: SlowStep = this.slowStep,
        descriptorLimit: DescriptorLimitPolicy = this.descriptorLimit,
        clocks: Clocks = this.clocks,
        endWork: CoroutineDispatcher = this.endWork,
        workers: CoroutineDispatcher = this.workers,
        sendBudget: SendBudget = this.sendBudget,
        interceptors: List<Interceptor> = this.interceptors,
        dialing: Dialing = this.dialing,
        networkChoice: NetworkChoice = this.networkChoice,
        aroundVpn: AroundVpnChoice = this.aroundVpn,
        movesIntoVpn: MovesIntoVpn = this.movesIntoVpn,
        // Bound to a dispatcher and an observer: kept while both are, made again when either changed.
        releases: Releases =
            if (endWork === this.endWork &&
                watch === this.watch &&
                clocks === this.clocks
            ) {
                this.releases
            } else {
                Releases(endWork, watch, clocks)
            },
    ): TransportConfig =
        TransportConfig(
            bufferFactory,
            readPolicy,
            writePolicy,
            connect,
            io,
            nameResolution,
            connectPacing,
            heldBytes,
            redialHints,
            maxFrameBytes,
            observing,
            watch,
            disclosure,
            slowStep,
            descriptorLimit,
            clocks,
            endWork,
            workers,
            sendBudget,
            interceptors,
            dialing,
            networkChoice,
            aroundVpn,
            movesIntoVpn,
            releases,
        )

    /** This config with a [Releases] of its own: what a [ConnectionScope] gives its opens, so that its end ends what they gave back. */
    internal fun withOwnReleases(): TransportConfig = with(releases = Releases(endWork, watch, clocks))

    /**
     * This config with [factory] for the memory of its connections, in place of the pool all connections share.
     *
     * A connection calls [factory]'s `allocate` on the thread of its loop, which serves other connections too: a factory that waits
     * there holds all of them. `BufferFactory.Default` can: on the JVM and Android its memory is freed by the garbage collector, and
     * an `allocate` that finds the limit reached waits for a collection. Keep the default, or pass a factory whose
     * memory is freed when its buffer is (`BufferFactory.deterministic()`), or a pool for many threads
     * (`BufferPool(threadingMode = ThreadingMode.MultiThreaded)`): a pool for one thread, which `BufferPool()` is, is refused with an
     * `IllegalArgumentException`, because it would lend one buffer to two owners. A connection keeps one read buffer of [factory]
     * while its reads keep coming, and gives it back once it read nothing for five to ten seconds.
     */
    fun withBufferFactory(factory: BufferFactory): TransportConfig = with(bufferFactory = factory.forManyThreads())

    fun withReadPolicy(policy: Deadline): TransportConfig = with(readPolicy = policy)

    fun withWritePolicy(policy: Deadline): TransportConfig = with(writePolicy = policy)

    /** The bound on one connect attempt: [withConnectTimeout]'s, else 15 seconds. */
    val connectTimeout: Duration
        get() =
            when (connect) {
                ConnectChoice.NotSet -> DEFAULT_CONNECT
                is ConnectChoice.Set -> connect.limit
            }

    /** [connectTimeout] when [withConnectTimeout] was called, else [fallback]: for a client with a default of its own that an app's choice beats. */
    @InternalSocketApi
    fun connectTimeoutOr(fallback: Duration): Duration =
        when (connect) {
            ConnectChoice.NotSet -> fallback
            is ConnectChoice.Set -> connect.limit
        }

    fun withConnectTimeout(timeout: Duration): TransportConfig = with(connect = ConnectChoice.Set(timeout))

    fun withIo(io: IoTuning): TransportConfig = with(io = io)

    fun withNameResolution(resolution: NameResolution): TransportConfig = with(nameResolution = resolution)

    fun withConnectPacing(pacing: ConnectPacing): TransportConfig = with(connectPacing = pacing)

    /**
     * This configuration dialing only the addresses [check] allows, for a program that connects to where a stranger says (a link
     * preview, a webhook, a followed redirect). TCP, QUIC and `openUdp` ask it about each address right before that address is
     * dialled, IP literals included; a refused one is not dialled, and a connect with no address allowed fails with
     * [TransportFailure.Connect.NotAllowed]. It replaces the check set before.
     *
     * A slow check fails the connect, and dials nothing: over TCP and `openUdp` it has one [connectTimeout] for each address, and the
     * dial then has its own; past it the failure is [TransportFailure.Timeout.CheckingAddress]. Over QUIC it uses up the connect's own time.
     *
     * The failure names the address a name came to, inside addresses included: log it, and tell the one who gave the name only that it
     * is not allowed.
     *
     * On Apple a TCP connect with a check resolves the name itself and dials the address, so a system proxy or a VPN that is chosen by
     * domain name does not see the name and is bypassed.
     *
     * ```kotlin
     * val config = TransportConfig.Default.withDialCheck(DialCheck.PublicAddressesOnly)
     * ```
     */
    fun withDialCheck(check: DialCheck): TransportConfig = with(dialing = dialingBy(check))

    /** This configuration with [choice] of the networks its connections may use. An app writes `withNetworks`, which is in `:transport-network`, where the device's networks are known. */
    @InternalSocketApi
    fun withNetworkChoice(choice: NetworkChoice): TransportConfig = with(networkChoice = choice)

    /**
     * This configuration going around a VPN as [around] says, whatever the protocol's own default is. Every protocol of this library stays in the
     * VPN by default ([AroundVpn.Never]).
     *
     * ```kotlin
     * val config = TransportConfig.Default.withAroundVpn(AroundVpn.Allowed)
     * ```
     *
     * With [AroundVpn.Allowed] a QUIC connection whose VPN stops answering may go on over mobile data, and one that may use only Wi-Fi dials over
     * the Wi-Fi below the VPN. It moves nothing by itself: a connection that the system routes, and that works, stays in the VPN.
     *
     * With [AroundVpn.Never] a dial whose only allowed network is beside the VPN fails at once, as [NetworkRefusal.BesideVpn]. **A VPN that comes up ends no connection
     * that already runs**: [AroundVpn.Never] decides where a connection starts and where it may move. A TCP connection or UDP channel finishes where it is,
     * and an HTTP client gives it no new call: its calls finish, it closes, and the next call dials under the rule, into the VPN where the choice allows it.
     * A network that is really gone still ends a connection ([TransportFailure.Closed.NetworkLost] with [NetworkEnd.Gone]).
     */
    fun withAroundVpn(around: AroundVpn): TransportConfig = with(aroundVpn = AroundVpnChoice.Set(around))

    /** This configuration with [moves]. An app writes `withIntoVpn`, which is in `:transport-network`. */
    @InternalSocketApi
    fun withMovesIntoVpn(moves: MovesIntoVpn): TransportConfig = with(movesIntoVpn = moves)

    /** What [withAroundVpn] chose, else [fallback]: the default of the protocol that asks, which has to name one. */
    @InternalSocketApi
    fun aroundVpnOr(fallback: AroundVpn): AroundVpn =
        when (aroundVpn) {
            AroundVpnChoice.NotSet -> fallback
            is AroundVpnChoice.Set -> aroundVpn.around
        }

    /**
     * This configuration holding at most [bytes] that came and are not read yet per connection ([heldBytes]).
     *
     * @throws LimitOutOfRange when [bytes] is less than one.
     */
    fun withHeldBytes(bytes: ByteCount): TransportConfig {
        if (bytes < 1.bytes) throw LimitOutOfRange(Limit.HeldBytes, bytes.inWholeBytes)
        return with(heldBytes = bytes)
    }

    /**
     * This configuration keeping at most [bytes] of a read's unread data, and receiving a message of at most [bytes]
     * ([maxFrameBytes]).
     *
     * @throws LimitOutOfRange when [bytes] is less than one.
     */
    fun withMaxFrameBytes(bytes: ByteCount): TransportConfig {
        if (bytes < 1.bytes) throw LimitOutOfRange(Limit.MessageBytes, bytes.inWholeBytes)
        return with(maxFrameBytes = bytes)
    }

    /** This configuration with [hints] heard while a session waits to dial again. */
    @ExperimentalSansIoApi
    fun withRedialHints(hints: RedialHints): TransportConfig = with(redialHints = hints)

    /**
     * This configuration telling [observer] what [layers] show of every connection, server and session made with it: connects
     * (their phases and their summary), ends, held steps, waits. Delivered off every connection's loop and off the caller, in
     * order, on a lane this call makes: a slow observer loses facts, counted as `Dropped`, and never slows a connection, even at
     * Debug. Several calls add up, each with its own layers and levels; a fact is told to each call that takes it.
     *
     * ```kotlin given="logger: Observer"
     * val config = TransportConfig.Default.observe(AllLayers.Info, logger)
     * ```
     */
    @ExperimentalSansIoApi
    fun observe(
        layers: Selection,
        observer: Observer,
    ): TransportConfig = if (observer === Observer.None) this else observing(observing + Observation.Live(layers, observer))

    /**
     * This configuration keeping what [layers] show in [recorder], stamped on [clocks]'s monotonic clock, made as this
     * config's disclosure says (hosts, paths and topics shown; credentials, query and header values hidden; message bytes
     * never). Nothing is written or sent anywhere by itself. A recorder's budget is its own: when it is spent it does as its
     * [WhenFull][com.ditchoom.sansio.WhenFull] says, and no connection waits. Several calls add up. With none (the default) nothing is built and no clock
     * is read.
     *
     * ```kotlin skip="Mqtt is a layer of another library"
     * val recorder = Recorder(8.MiB, WhenFull.DropOldest)
     * val config = TransportConfig.Default.observe(Mqtt.Debug + Tcp.Warning, recorder)
     * ```
     */
    @ExperimentalSansIoApi
    fun observe(
        layers: Selection,
        recorder: Recorder<*>,
    ): TransportConfig {
        recorder.runsOn(ObserverDrains)
        return observing(observing + Observation.Kept(layers, recorder))
    }

    /** The monotonic clock this config's deadlines run on, the one `retry` should wait on, as `Http.clock` is for a client. */
    @ExperimentalSansIoApi
    val clock: Clock get() = clocks.monotonic

    /**
     * This configuration wrapping every dial, QUIC stream open, WebTransport session open and HTTP/3 request made with it in
     * [interceptor], outside every interceptor it already has: `config.withInterceptor(a).withInterceptor(b)` runs `b` first.
     * The interceptor runs in the caller's coroutine, once per dial, open or request, and never per packet or chunk: it decides
     * whether, when and how often the rest of the chain runs (a retry), and what the call answers. With none (the default)
     * nothing is built and nothing suspends. What an interceptor does shows in the facts of [observe]: each attempt of a
     * repeated dial tells its own connect facts.
     *
     * Only what the interceptors answer is the caller's. An interceptor that dials again after a dial that connected, or answers a
     * failure in its place, may count on the earlier connection being closed: once the interceptors have answered, so until then
     * both are open. The call does not wait for that close, and a connection that an attempt makes after the answer is closed too.
     * The same goes for a stream, a session and a response, which are cut with their protocol's cancel code.
     *
     * ```kotlin
     * import com.ditchoom.sansio.call.RetryPolicy
     * import com.ditchoom.sansio.call.retry
     *
     * val base = TransportConfig.Default
     * val config = base.withInterceptor(retry(RetryPolicy.Default, base.clock))
     * ```
     */
    @ExperimentalSansIoApi
    fun withInterceptor(interceptor: Interceptor): TransportConfig = with(interceptors = listOf(interceptor) + interceptors)

    private fun observing(next: List<Observation>): TransportConfig =
        with(observing = next, watch = Watch.of(next, ObserverDrains.on(endWork), clocks.monotonic, disclosure))

    /**
     * This configuration whose facts show the values of the query parameters [names] (`?page=2`); every other query value
     * is told by its size, and credentials (`token`, `password`, ...) are never shown. Where everything is already shown
     * ([withSecretsShown], a simulated network) it changes nothing.
     */
    @ExperimentalSansIoApi
    fun withShownQuery(vararg names: String): TransportConfig =
        withDisclosure(
            when (val now = disclosure) {
                is Disclosure.Production -> now.showingQuery(*names)
                is Disclosure.Everything -> now
            },
        )

    /** This configuration whose facts show the values of the header fields [names]; credentials are never shown. */
    @ExperimentalSansIoApi
    fun withShownHeaders(vararg names: String): TransportConfig =
        withDisclosure(
            when (val now = disclosure) {
                is Disclosure.Production -> now.showingHeaders(*names)
                is Disclosure.Everything -> now
            },
        )

    /**
     * This configuration whose facts carry passwords, tokens and every query and header value in clear text. For an
     * internal run on a real network; a simulated network (a test's `FakeNetwork`) shows everything by itself.
     */
    @ShowsSecrets
    @ExperimentalSansIoApi
    fun withSecretsShown(): TransportConfig = withDisclosure(Disclosure.Everything)

    /** This configuration whose facts are told with [next]'s disclosure: a simulated network's choice. */
    @InternalSocketApi
    fun withDisclosure(next: Disclosure): TransportConfig = with(disclosure = next, watch = watch.disclosing(next))

    /** This configuration reporting a dispatcher step as [StepHeld] as [slowStep] says. */
    fun withSlowStep(slowStep: SlowStep): TransportConfig = with(slowStep = slowStep)

    /**
     * This configuration with a server's bind doing [policy] about the process's open-file limit. By default
     * ([DescriptorLimitPolicy.RaiseToHard]) the first server bind of a Kotlin/Native process raises the soft limit to the
     * hard one; an embedder that manages limits itself opts out with [DescriptorLimitPolicy.LeaveAsIs]. Either way a bind
     * that finds the limit below 4096 tells the observer a [DescriptorLimitLow].
     *
     * ```kotlin
     * bindTcp(BindTo.anyAddress(Port(7000)), ServerTls.Plaintext, config = TransportConfig.Default.withDescriptorLimit(DescriptorLimitPolicy.LeaveAsIs)) { serve { readEach { write(this) } } }
     * ```
     */
    fun withDescriptorLimit(policy: DescriptorLimitPolicy): TransportConfig = with(descriptorLimit = policy)

    /**
     * This configuration letting a connection owe its peer [high] bytes from `write(value, codec)` before a writer waits,
     * and resuming the waiting writers once it owes [low] or fewer; [run] is the size of one run of memory the writes
     * are encoded into (a value larger than a run is written whole, off the caller's thread). The defaults
     * ([SendBudget.Default]) were measured, see docs/perf-log.md.
     *
     * @throws IllegalArgumentException unless `0 <= low < high` and `run <= high`.
     */
    fun withSendBudget(
        high: ByteCount,
        low: ByteCount,
        run: ByteCount = SendBudget.RUN_BYTES.bytes,
    ): TransportConfig = with(sendBudget = SendBudget(high.inWholeBytes.toInt(), low.inWholeBytes.toInt(), run.inWholeBytes.toInt()))

    /** This configuration with [budget], as it was made: for the measurement of a variant. */
    @InternalIoApi
    fun withSendBudget(budget: SendBudget): TransportConfig = with(sendBudget = budget)

    /** This configuration reading time on [clocks]: a simulation's virtual clocks. Production never sets it. */
    @InternalIoApi
    fun withClocks(clocks: Clocks): TransportConfig =
        with(
            clocks = clocks,
            watch = Watch.of(observing, ObserverDrains.on(endWork), clocks.monotonic, disclosure),
        )

    /**
     * This configuration running an owner's ending work on [dispatcher], and a server's handlers unless [withWorkers] named their place: a
     * simulation's, which its test steps. Production never sets it.
     * Its observers are told on [dispatcher] as well, in the test's own steps and on its thread: an observer there must return,
     * never wait for something the test does later (nothing else runs to let it go).
     */
    @InternalIoApi
    fun withEndWork(dispatcher: CoroutineDispatcher): TransportConfig =
        with(
            endWork = dispatcher,
            workers = if (workers === Default.workers) dispatcher else workers,
            watch = Watch.of(observing, ObserverDrains.on(dispatcher), clocks.monotonic, disclosure),
        )

    /**
     * This configuration running the handlers of a server on [workers]: a connection's of a TCP server, a request's and a WebTransport offer's of
     * an HTTP server. A handler that blocks its thread holds up what else runs on [workers], never the connections: they are read and written
     * elsewhere. `Dispatchers.Default` by default, so code that blocks (a database driver) belongs in `withContext(Dispatchers.IO)`, or here.
     * A handler of raw QUIC (`bindQuic`) runs on QUIC's own workers and does not read this.
     */
    fun withWorkers(workers: CoroutineDispatcher): TransportConfig = with(workers = workers)

    override fun equals(other: Any?): Boolean =
        other is TransportConfig &&
            bufferFactory == other.bufferFactory &&
            readPolicy == other.readPolicy &&
            writePolicy == other.writePolicy &&
            connect == other.connect &&
            io == other.io &&
            nameResolution == other.nameResolution &&
            connectPacing == other.connectPacing &&
            heldBytes == other.heldBytes &&
            redialHints == other.redialHints &&
            maxFrameBytes == other.maxFrameBytes &&
            sameObserving(other.observing) &&
            disclosure == other.disclosure &&
            slowStep == other.slowStep &&
            descriptorLimit == other.descriptorLimit &&
            clocks === other.clocks &&
            endWork == other.endWork &&
            workers == other.workers &&
            sendBudget == other.sendBudget &&
            interceptors == other.interceptors &&
            dialing == other.dialing &&
            networkChoice == other.networkChoice &&
            aroundVpn == other.aroundVpn

    /** Whether [other] asks for the same layers of the same destinations, in the same order. */
    private fun sameObserving(other: List<Observation>): Boolean {
        if (observing.size != other.size) return false
        for (i in observing.indices) {
            val a = observing[i]
            val b = other[i]
            val same =
                when (a) {
                    is Observation.Live -> b is Observation.Live && a.observer == b.observer
                    is Observation.Kept -> b is Observation.Kept && a.recorder === b.recorder
                }
            if (!same || a.layers.toString() != b.layers.toString()) return false
        }
        return true
    }

    override fun hashCode(): Int {
        var h = bufferFactory.hashCode()
        h = 31 * h + readPolicy.hashCode()
        h = 31 * h + writePolicy.hashCode()
        h = 31 * h + connect.hashCode()
        h = 31 * h + io.hashCode()
        h = 31 * h + nameResolution.hashCode()
        h = 31 * h + connectPacing.hashCode()
        h = 31 * h + heldBytes.hashCode()
        h = 31 * h + redialHints.hashCode()
        h = 31 * h + maxFrameBytes.hashCode()
        h = 31 * h + observing.size
        h = 31 * h + disclosure.hashCode()
        h = 31 * h + slowStep.hashCode()
        h = 31 * h + descriptorLimit.hashCode()
        h = 31 * h + clocks.hashCode()
        h = 31 * h + endWork.hashCode()
        h = 31 * h + workers.hashCode()
        h = 31 * h + sendBudget.hashCode()
        h = 31 * h + interceptors.size
        h = 31 * h + dialing.hashCode()
        h = 31 * h + networkChoice.hashCode()
        return 31 * h + aroundVpn.hashCode()
    }

    override fun toString(): String =
        "TransportConfig(readPolicy=$readPolicy, writePolicy=$writePolicy, connectTimeout=$connectTimeout, " +
            "io=$io, nameResolution=$nameResolution, " +
            "connectPacing=$connectPacing, dialCheck=$dialCheck, networks=$networks, aroundVpn=$aroundVpn, " +
            "heldBytes=$heldBytes, redialHints=$redialHints, maxFrameBytes=$maxFrameBytes, " +
            "observing=$observing, interceptors=$interceptors, slowStep=$slowStep, descriptorLimit=$descriptorLimit)"

    companion object {
        /** 64 MiB: `Limits.Default.maxHeldBytes`. */
        val DEFAULT_HELD_BYTES: ByteCount = 64.MiB

        /** Plaintext; reads and writes wait without a limit, 15 s per connect attempt, the platform's resolver. */
        val Default: TransportConfig =
            TransportConfig(
                bufferFactory = BufferPool.io,
                readPolicy = Deadline.UntilClosed,
                writePolicy = Deadline.UntilClosed,
                connect = ConnectChoice.NotSet,
                io = IoTuning.Default,
                nameResolution = NameResolution.Platform,
                connectPacing = ConnectPacing.Staggered.RECOMMENDED,
                heldBytes = DEFAULT_HELD_BYTES,
                redialHints = RedialHints.None,
                maxFrameBytes = DEFAULT_MAX_FRAME_BYTES,
                observing = emptyList(),
                watch = Watch.Off,
                disclosure = Disclosure.Default,
                slowStep = SlowStep.Over.fixed(100.milliseconds),
                descriptorLimit = DescriptorLimitPolicy.RaiseToHard,
                clocks = Clocks.System,
                endWork = blockingWork,
                workers = Dispatchers.Default,
                sendBudget = SendBudget.Default,
                interceptors = emptyList(),
                dialing = Dialing.Unchecked,
                networkChoice = NetworkChoice.Any,
                aroundVpn = AroundVpnChoice.NotSet,
                movesIntoVpn = MovesIntoVpn.NotSaid,
                releases = Releases(blockingWork, Watch.Off),
            )
    }
}

/** When a connection moves into a VPN that came up beside it: a slot of the config for `:transport-network`'s `IntoVpn`, which alone implements it. */
@InternalSocketApi
interface MovesIntoVpn {
    /** The app said nothing. */
    data object NotSaid : MovesIntoVpn
}

/**
 * What a session's socket transport hears while it waits to dial again: [idle] returns at [until] on [clock], or earlier
 * when it told [redial] something worth dialing for (the network came back, or changed). [None] hears nothing: the
 * session redials on its plan alone. `transport`'s `TransportConfig.withNetworkMonitor()` is the one the library
 * ships. A one-off connect never reads it: it always dials and answers by its own timeout.
 */
@ExperimentalSansIoApi
fun interface RedialHints {
    suspend fun idle(
        clock: Clock,
        until: Nanos,
        redial: Redial,
    )

    /** [idle], and what it hears told to [watch]'s observer as well (transport's `NetworkChanged`). */
    suspend fun idle(
        clock: Clock,
        until: Nanos,
        redial: Redial,
        watch: Watch,
    ) = idle(clock, until, redial)

    companion object {
        /** Nothing heard: sleeps until the plan's next dial, or until the session is closed. */
        val None: RedialHints get() = NoRedialHints
    }
}

/** An object of its own: made by [RedialHints]' initialiser, it and [RedialHints] would each initialise the other. */
@ExperimentalSansIoApi
private object NoRedialHints : RedialHints {
    override suspend fun idle(
        clock: Clock,
        until: Nanos,
        redial: Redial,
    ) = clock.sleepUntilOrRung(until, redial)

    override fun toString(): String = "RedialHints.None"
}

/**
 * What a connection reads with: [Default], changed by [withReadBufferSize], which answers a new value. A TCP connection's socket
 * options (TCP_NODELAY, the kernel buffers) are `:tcp`'s `TcpOptions`.
 *
 * ```kotlin
 * TransportConfig.Default.withIo(IoTuning.Default.withReadBufferSize(128.KiB))
 * ```
 */
class IoTuning private constructor(
    /**
     * Read buffer size in bytes, 64 KiB by default: what one read takes while reads fit it, and what a connection waiting
     * on a read holds (io_uring holds it while it waits; the JVM's owned loop only while bytes are being read). A read
     * that fills it doubles the next one, up to twice this, and four small reads in a row halve it back, so the bytes of a
     * 65 600 B message are one read, not 65 536 B and a tail. Never
     * SO_RCVBUF, which is the kernel's window and reached 2 MB a socket on Android. Measured 12-07: 16 KiB cut bulk
     * reads from 1438 to 405 MiB/s (4x the completions per byte), so it is not the default.
     */
    val readBufferSize: ByteCount,
) {
    /** Reads of at most [bytes] ([readBufferSize]). */
    fun withReadBufferSize(bytes: ByteCount): IoTuning = IoTuning(bytes)

    override fun equals(other: Any?): Boolean = other is IoTuning && readBufferSize == other.readBufferSize

    override fun hashCode(): Int = readBufferSize.hashCode()

    override fun toString(): String = "IoTuning(readBufferSize=$readBufferSize)"

    companion object {
        /** Reads of at most 64 KiB. */
        val Default: IoTuning = IoTuning(64.KiB)
    }
}

/** Whether the connect timeout was chosen: one value, so a choice and a default cannot contradict each other. */
internal sealed interface ConnectChoice {
    object NotSet : ConnectChoice

    data class Set(
        val limit: Duration,
    ) : ConnectChoice
}

/** Whether the app said if its connections may go around a VPN: without its word the protocol's default holds. */
internal sealed interface AroundVpnChoice {
    data object NotSet : AroundVpnChoice

    @Value
    class Set(
        val around: AroundVpn,
    ) : AroundVpnChoice
}

private val DEFAULT_CONNECT: Duration = 15.seconds
