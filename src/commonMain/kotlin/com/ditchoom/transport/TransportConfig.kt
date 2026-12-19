package com.ditchoom.transport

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
import com.ditchoom.outcome.Limit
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
import com.ditchoom.tcp.AdaptiveReadSize
import com.ditchoom.tcp.KernelBuffer
import com.ditchoom.tcp.SocketNetwork
import com.ditchoom.tcp.TcpOption
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.TlsServerConfig
import com.ditchoom.transport.tls.Tls
import com.ditchoom.transport.tls.TlsIdentity
import kotlinx.coroutines.CoroutineDispatcher
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The single, immutable, injected-once configuration of a connection. Start from [Default] and change what differs with
 * `with…`; every knob a connection reads lives here, never on a global or a per-call default:
 *
 * ```
 * val config = TransportConfig.Default.withTls(TlsConfig.Default).withConnectTimeout(5.seconds).withNoDelay()
 * connectTcp(Dial("example.com", 443), config) { … }
 * ```
 *
 * - [bufferFactory]: how read buffers are allocated (platform-aware default).
 * - [readPolicy] / [writePolicy]: the deadline policy of the connection's reads and writes. A request/response transport
 *   keeps [Deadline.Within]; a persistent stream overrides to [Deadline.UntilClosed]. For a protocol that multiplexes
 *   streams over one connection (HTTP/3), [readPolicy] bounds a read waiting for something the peer already owes, never
 *   a stream idle by design (control, QPACK), whose reads pass [Duration.INFINITE] and leave liveness to the idle timeout.
 *   Writes default to [Deadline.UntilClosed]: a stalled write is TCP flow control and suspends; only an opt-in
 *   [Deadline.Within] fails, and destructively (RFC_WRITE_TIMEOUT_CONTRACT.md).
 * - [connectTimeout]: bound on the connect handshake itself, per address attempted.
 * - TLS ([withTls]): the handshake a connect completes before it answers; plaintext by default.
 * - [nameResolution]: how a connect turns a name into addresses ([NameResolution]): the platform's way by default, or a
 *   caller's [HostResolver] whose candidates are tried in order on every platform.
 * - [connectPacing]: how attempts across those addresses are paced ([ConnectPacing]): RFC 8305 §5 staggered by default.
 *   Apple's and Node's [NameResolution.Platform] TCP paths hand one endpoint to the platform's own race and ignore it.
 * - [io]: platform I/O and TCP knobs ([IoTuning]).
 * - [heldBytes]: the most bytes a sans-io session's connection holds read and not yet released; past it the connection
 *   stops reading, so a slow consumer holds the peer back at this bound. 64 MiB by default.
 * - [maxFrameBytes]: the most unread bytes a read keeps, and the largest message `receive` takes, unless the call names its
 *   own bound. 4 MiB by default. Separate from [heldBytes], which holds a sans-io session back.
 * - [observing]: who is told what its connections do, and what a recorder keeps, by layers and levels ([observe]);
 *   [slowStep]: when a dispatcher step is reported held.
 * - [withNetwork]: a test's [SocketNetwork] in place of the operating system's; every connect and bind in this module reads it.
 * - [redialHints]: what a session's transport hears while it waits to dial again ([RedialHints]); `transport`'s
 *   `withNetworkMonitor()` sets it. A one-off connect never reads it.
 */
@OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)
class TransportConfig private constructor(
    val bufferFactory: BufferFactory,
    val readPolicy: Deadline,
    val writePolicy: Deadline,
    val connectTimeout: Duration,
    private val security: Security,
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
    /** Where this configuration's connects and binds get their sockets ([withNetwork]); the transport module reads it. */
    @property:InternalSocketApi
    val reach: Reach,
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
    /** How much a connection may owe its peer from `write(value, codec)` before a writer waits ([withSendBudget]). */
    @property:InternalIoApi
    val sendBudget: SendBudget,
    /** The interceptors [withInterceptor] added, outermost first; empty by default. */
    @property:ExperimentalSansIoApi
    val interceptors: List<Interceptor>,
) {
    /** [interceptors] as the chain every dial, stream open, session open and request runs through; [Interceptors.None] when there are none. */
    @InternalSocketApi
    val interceptorChain: Interceptors =
        if (interceptors.isEmpty()) Interceptors.None else Interceptors.of(interceptors[0], *interceptors.drop(1).toTypedArray())

    /** Where sockets come from: the operating system, or a [SocketNetwork] a test supplied. */
    @InternalSocketApi
    sealed interface Reach {
        object Os : Reach

        class Through(
            val network: SocketNetwork,
        ) : Reach
    }

    /** Plaintext, or the TLS a connect completes. */
    private sealed interface Security {
        object Plain : Security

        class Tls(
            val config: TlsConfig,
        ) : Security

        class ServerTls(
            val config: TlsServerConfig,
        ) : Security
    }

    private fun with(
        bufferFactory: BufferFactory = this.bufferFactory,
        readPolicy: Deadline = this.readPolicy,
        writePolicy: Deadline = this.writePolicy,
        connectTimeout: Duration = this.connectTimeout,
        security: Security = this.security,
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
        reach: Reach = this.reach,
        descriptorLimit: DescriptorLimitPolicy = this.descriptorLimit,
        clocks: Clocks = this.clocks,
        endWork: CoroutineDispatcher = this.endWork,
        sendBudget: SendBudget = this.sendBudget,
        interceptors: List<Interceptor> = this.interceptors,
    ): TransportConfig =
        TransportConfig(
            bufferFactory,
            readPolicy,
            writePolicy,
            connectTimeout,
            security,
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
            reach,
            descriptorLimit,
            clocks,
            endWork,
            sendBudget,
            interceptors,
        )

    fun withBufferFactory(factory: BufferFactory): TransportConfig = with(bufferFactory = factory)

    fun withReadPolicy(policy: Deadline): TransportConfig = with(readPolicy = policy)

    fun withWritePolicy(policy: Deadline): TransportConfig = with(writePolicy = policy)

    fun withConnectTimeout(timeout: Duration): TransportConfig = with(connectTimeout = timeout)

    /** This configuration completing a TLS handshake configured by [tls] before a connect answers. */
    fun withTls(tls: TlsConfig): TransportConfig = with(security = Security.Tls(tls))

    /** This configuration making a server complete a TLS handshake configured by [tls] with every connection it accepts. */
    fun withServerTls(tls: TlsServerConfig): TransportConfig = with(security = Security.ServerTls(tls))

    /**
     * This configuration making a server present [identity] with every connection it accepts, with the defaults of
     * [TlsServerConfig.of]: TLS 1.2 and newer, no client authentication, no application protocol picked.
     */
    fun withServerTls(identity: TlsIdentity): TransportConfig = withServerTls(TlsServerConfig.of(identity))

    /** This configuration without TLS, client or server. */
    fun withoutTls(): TransportConfig = with(security = Security.Plain)

    fun withIo(io: IoTuning): TransportConfig = with(io = io)

    /** This configuration with TCP_NODELAY on: small writes leave at once (WebSocket, MQTT, HTTP). */
    fun withNoDelay(): TransportConfig = with(io = io.withNoDelay())

    fun withNameResolution(resolution: NameResolution): TransportConfig = with(nameResolution = resolution)

    fun withConnectPacing(pacing: ConnectPacing): TransportConfig = with(connectPacing = pacing)

    /**
     * This configuration holding at most [bytes] read and not yet released per connection ([heldBytes]).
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
     * ```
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
     * [WhenFull] says, and no connection waits. Several calls add up. With none (the default) nothing is built and no clock
     * is read.
     *
     * ```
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
     * ```
     * val base = TransportConfig.Default
     * val config = base.withInterceptor(retry(RetryPolicy.Default, base.clock))
     * ```
     */
    @ExperimentalSansIoApi
    fun withInterceptor(interceptor: Interceptor): TransportConfig = with(interceptors = listOf(interceptor) + interceptors)

    private fun observing(next: List<Observation>): TransportConfig =
        with(observing = next, watch = Watch.of(next, ObserverDrains, clocks.monotonic, disclosure))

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
     * internal run on a real network; a simulated network ([withNetwork] of a test's `FakeNetwork`) shows everything by itself.
     */
    @ShowsSecrets
    @ExperimentalSansIoApi
    fun withSecretsShown(): TransportConfig = withDisclosure(Disclosure.Everything)

    private fun withDisclosure(next: Disclosure): TransportConfig = with(disclosure = next, watch = watch.disclosing(next))

    /** This configuration reporting a dispatcher step as [StepHeld] as [slowStep] says. */
    fun withSlowStep(slowStep: SlowStep): TransportConfig = with(slowStep = slowStep)

    /**
     * This configuration with every connect and bind made on [network], a test's [SocketNetwork] such as `:testkit`'s
     * `FakeNetwork`, in place of the operating system's.
     */
    fun withNetwork(network: SocketNetwork): TransportConfig =
        with(
            reach = Reach.Through(network),
            disclosure = network.disclosure(disclosure),
            watch = watch.disclosing(network.disclosure(disclosure)),
        )

    /**
     * This configuration with a server's bind doing [policy] about the process's open-file limit. By default
     * ([DescriptorLimitPolicy.RaiseToHard]) the first server bind of a Kotlin/Native process raises the soft limit to the
     * hard one; an embedder that manages limits itself opts out with [DescriptorLimitPolicy.LeaveAsIs]. Either way a bind
     * that finds the limit below [LOW_DESCRIPTOR_LIMIT] tells the observer a [DescriptorLimitLow].
     *
     * ```
     * bindTcp(BindTo.anyAddress(Port(7000)), TransportConfig.Default.withDescriptorLimit(DescriptorLimitPolicy.LeaveAsIs))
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
            watch = Watch.of(observing, ObserverDrains, clocks.monotonic, disclosure),
        )

    /** This configuration running an owner's ending work on [dispatcher]: a simulation's, which its test steps. Production never sets it. */
    @InternalIoApi
    fun withEndWork(dispatcher: CoroutineDispatcher): TransportConfig = with(endWork = dispatcher)

    /**
     * The TLS a connect completes ([withTls]), or null for plaintext ([withoutTls]). What a connected socket settled is
     * its own `tls`.
     */
    val tls: TlsConfig?
        get() =
            when (val now = security) {
                Security.Plain -> null
                is Security.Tls -> now.config
                is Security.ServerTls -> null
            }

    /** The TLS a server completes with every connection it accepts ([withServerTls]), or null for plaintext. */
    val serverTls: TlsServerConfig?
        get() = (security as? Security.ServerTls)?.config

    override fun equals(other: Any?): Boolean =
        other is TransportConfig &&
            bufferFactory == other.bufferFactory &&
            readPolicy == other.readPolicy &&
            writePolicy == other.writePolicy &&
            connectTimeout == other.connectTimeout &&
            tls == other.tls &&
            serverTls == other.serverTls &&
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
            sendBudget == other.sendBudget &&
            interceptors == other.interceptors &&
            reachKey() == other.reachKey()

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

    private fun reachKey(): Any =
        when (val r = reach) {
            Reach.Os -> Reach.Os
            is Reach.Through -> r.network
        }

    override fun hashCode(): Int {
        var h = bufferFactory.hashCode()
        h = 31 * h + readPolicy.hashCode()
        h = 31 * h + writePolicy.hashCode()
        h = 31 * h + connectTimeout.hashCode()
        h = 31 * h + tls.hashCode()
        h = 31 * h + serverTls.hashCode()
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
        h = 31 * h + sendBudget.hashCode()
        h = 31 * h + interceptors.size
        return 31 * h + reachKey().hashCode()
    }

    override fun toString(): String =
        "TransportConfig(readPolicy=$readPolicy, writePolicy=$writePolicy, connectTimeout=$connectTimeout, " +
            "tls=${tls ?: "none"}, serverTls=${serverTls ?: "none"}, io=$io, nameResolution=$nameResolution, " +
            "connectPacing=$connectPacing, " +
            "heldBytes=$heldBytes, redialHints=$redialHints, maxFrameBytes=$maxFrameBytes, " +
            "observing=$observing, interceptors=$interceptors, slowStep=$slowStep, descriptorLimit=$descriptorLimit, reach=${reachKey()})"

    companion object {
        /** 64 MiB: `Limits.Default.maxHeldBytes`. */
        val DEFAULT_HELD_BYTES: ByteCount = 64.MiB

        /** Plaintext; reads bounded at 15 s, writes back-pressured, 15 s per connect attempt, the platform's resolver. */
        val Default: TransportConfig =
            TransportConfig(
                bufferFactory = BufferPool.io,
                readPolicy = Deadline.Within(15.seconds),
                writePolicy = Deadline.UntilClosed,
                connectTimeout = 15.seconds,
                security = Security.Plain,
                io = IoTuning.Default,
                nameResolution = NameResolution.Platform,
                connectPacing = ConnectPacing.Staggered.RECOMMENDED,
                heldBytes = DEFAULT_HELD_BYTES,
                redialHints = RedialHints.None,
                maxFrameBytes = DEFAULT_MAX_FRAME_BYTES,
                observing = emptyList(),
                watch = Watch.Off,
                disclosure = Disclosure.Default,
                slowStep = SlowStep.Over(100.milliseconds),
                reach = Reach.Os,
                descriptorLimit = DescriptorLimitPolicy.RaiseToHard,
                clocks = Clocks.System,
                endWork = blockingWork,
                sendBudget = SendBudget.Default,
                interceptors = emptyList(),
            )
    }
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
        /** Nothing heard: sleeps until the plan's next dial. */
        val None: RedialHints =
            object : RedialHints {
                override suspend fun idle(
                    clock: Clock,
                    until: Nanos,
                    redial: Redial,
                ) = clock.sleepUntil(until)

                override fun toString(): String = "RedialHints.None"
            }
    }
}

/**
 * A connection's TCP options and read size: [Default], changed by the `with` functions, each answering a new value.
 *
 * ```
 * TransportConfig.Default.withIo(IoTuning.Default.withNoDelay().withReceiveBuffer(4 shl 20))
 * ```
 */
class IoTuning private constructor(
    /** The TCP options turned on; every other is left as the platform has it (off). */
    val options: Set<TcpOption>,
    /** SO_RCVBUF: the kernel's receive window for the socket. */
    val receiveBuffer: KernelBuffer,
    /** SO_SNDBUF: the kernel's send buffer for the socket. */
    val sendBuffer: KernelBuffer,
    /**
     * Read buffer size in bytes, 64 KiB by default: what one read takes while reads fit it, and what a connection waiting
     * on a read holds (io_uring holds it while it waits; the JVM's owned loop only while bytes are being read). A read
     * that fills it doubles the next one, up to twice this, and four small reads in a row halve it back ([AdaptiveReadSize]),
     * so the bytes of a 65 600 B message are one read, not 65 536 B and a tail. Never
     * SO_RCVBUF, which is the kernel's window and reached 2 MB a socket on Android. Measured 12-07: 16 KiB cut bulk
     * reads from 1438 to 405 MiB/s (4x the completions per byte), so it is not the default.
     */
    val readBufferSize: ByteCount,
) {
    private fun with(
        options: Set<TcpOption> = this.options,
        receiveBuffer: KernelBuffer = this.receiveBuffer,
        sendBuffer: KernelBuffer = this.sendBuffer,
        readBufferSize: ByteCount = this.readBufferSize,
    ): IoTuning = IoTuning(options, receiveBuffer, sendBuffer, readBufferSize)

    /** TCP_NODELAY on: small writes leave at once (WebSocket, MQTT, HTTP). */
    fun withNoDelay(): IoTuning = with(options = options + TcpOption.NoDelay)

    /** SO_KEEPALIVE on: the kernel probes an idle connection. */
    fun withKeepAlive(): IoTuning = with(options = options + TcpOption.KeepAlive)

    /** SO_REUSEADDR on. */
    fun withReuseAddress(): IoTuning = with(options = options + TcpOption.ReuseAddress)

    /** SO_RCVBUF of [bytes]. */
    fun withReceiveBuffer(bytes: ByteCount): IoTuning = with(receiveBuffer = KernelBuffer.Bytes(bytes))

    /** SO_SNDBUF of [bytes]. */
    fun withSendBuffer(bytes: ByteCount): IoTuning = with(sendBuffer = KernelBuffer.Bytes(bytes))

    /** Reads of at most [bytes] ([readBufferSize]). */
    fun withReadBufferSize(bytes: ByteCount): IoTuning = with(readBufferSize = bytes)

    override fun equals(other: Any?): Boolean =
        other is IoTuning &&
            options == other.options &&
            receiveBuffer == other.receiveBuffer &&
            sendBuffer == other.sendBuffer &&
            readBufferSize == other.readBufferSize

    override fun hashCode(): Int {
        var h = options.hashCode()
        h = 31 * h + receiveBuffer.hashCode()
        h = 31 * h + sendBuffer.hashCode()
        return 31 * h + readBufferSize.hashCode()
    }

    override fun toString(): String =
        "IoTuning(options=$options, receiveBuffer=$receiveBuffer, sendBuffer=$sendBuffer, readBufferSize=$readBufferSize)"

    companion object {
        /** No TCP option turned on, the kernel's own buffer sizes, reads of at most 64 KiB. */
        val Default: IoTuning = IoTuning(emptySet(), KernelBuffer.System, KernelBuffer.System, 64.KiB)
    }
}
