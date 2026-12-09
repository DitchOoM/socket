package com.ditchoom.socket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.outcome.Limit
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LimitOutOfRange
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Redial
import com.ditchoom.sansio.Watch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The single, immutable, injected-once configuration of a connection. Start from [Default] and change what differs with
 * `with…`; every knob a connection reads lives here, never on a global or a per-call default:
 *
 * ```
 * val config = TransportConfig.Default.withTls(TlsConfig.Default).withConnectTimeout(5.seconds).withNoDelay()
 * ClientSocket.connect("example.com", 443, config) { … }
 * ```
 *
 * - [bufferFactory]: how read buffers are allocated (platform-aware default).
 * - [readPolicy] / [writePolicy]: the deadline policy of the connection's reads and writes. A request/response transport
 *   keeps [ReadPolicy.Bounded]; a persistent stream overrides to [ReadPolicy.UntilClosed]. For a protocol that multiplexes
 *   streams over one connection (HTTP/3), [readPolicy] bounds a read waiting for something the peer already owes, never
 *   a stream idle by design (control, QPACK), whose reads pass [Duration.INFINITE] and leave liveness to the idle timeout.
 *   Writes default to [WritePolicy.UntilClosed]: a stalled write is TCP flow control and suspends; only an opt-in
 *   [WritePolicy.Bounded] fails, and destructively (RFC_WRITE_TIMEOUT_CONTRACT.md).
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
 * - [observer]: who is told what its connections do ([withObserver]); [slowStep]: when a dispatcher step is reported held.
 * - [withNetwork]: a test's [SocketNetwork] in place of the operating system's; every connect and bind in this module reads it.
 * - [redialHints]: what a session's transport hears while it waits to dial again ([RedialHints]); `socket-network`'s
 *   `withNetworkMonitor()` sets it. A one-off connect never reads it.
 */
@OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)
class TransportConfig private constructor(
    val bufferFactory: BufferFactory,
    val readPolicy: ReadPolicy,
    val writePolicy: WritePolicy,
    val connectTimeout: Duration,
    private val security: Security,
    val io: IoTuning,
    val nameResolution: NameResolution,
    val connectPacing: ConnectPacing,
    val heldBytes: Long,
    @property:ExperimentalSansIoApi
    val redialHints: RedialHints,
    val maxFrameBytes: Int,
    /** Who is told what connections and servers made with this config do ([withObserver]); [Observer.None] by default. */
    @property:ExperimentalSansIoApi
    val observer: Observer,
    /** [observer]'s delivery lane, made once per [withObserver]: what connections offer their events to. */
    @property:InternalSocketApi
    val watch: Watch,
    /** When a dispatcher step counts as held and is reported as [StepHeld]; [SlowStep.Over] 100 ms by default. */
    val slowStep: SlowStep,
    private val reach: Reach,
) {
    /** Where sockets come from: the operating system, or a [SocketNetwork] a test supplied. */
    private sealed interface Reach {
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
    }

    private fun with(
        bufferFactory: BufferFactory = this.bufferFactory,
        readPolicy: ReadPolicy = this.readPolicy,
        writePolicy: WritePolicy = this.writePolicy,
        connectTimeout: Duration = this.connectTimeout,
        security: Security = this.security,
        io: IoTuning = this.io,
        nameResolution: NameResolution = this.nameResolution,
        connectPacing: ConnectPacing = this.connectPacing,
        heldBytes: Long = this.heldBytes,
        redialHints: RedialHints = this.redialHints,
        maxFrameBytes: Int = this.maxFrameBytes,
        observer: Observer = this.observer,
        watch: Watch = this.watch,
        slowStep: SlowStep = this.slowStep,
        reach: Reach = this.reach,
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
            observer,
            watch,
            slowStep,
            reach,
        )

    fun withBufferFactory(factory: BufferFactory): TransportConfig = with(bufferFactory = factory)

    fun withReadPolicy(policy: ReadPolicy): TransportConfig = with(readPolicy = policy)

    fun withWritePolicy(policy: WritePolicy): TransportConfig = with(writePolicy = policy)

    fun withConnectTimeout(timeout: Duration): TransportConfig = with(connectTimeout = timeout)

    /** This configuration completing a TLS handshake configured by [tls] before a connect answers. */
    fun withTls(tls: TlsConfig): TransportConfig = with(security = Security.Tls(tls))

    /** This configuration without TLS. */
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
    fun withHeldBytes(bytes: Long): TransportConfig {
        if (bytes < 1) throw LimitOutOfRange(Limit.HeldBytes, bytes)
        return with(heldBytes = bytes)
    }

    /**
     * This configuration keeping at most [bytes] of a read's unread data, and receiving a message of at most [bytes]
     * ([maxFrameBytes]).
     *
     * @throws LimitOutOfRange when [bytes] is less than one.
     */
    fun withMaxFrameBytes(bytes: Int): TransportConfig {
        if (bytes < 1) throw LimitOutOfRange(Limit.MessageBytes, bytes.toLong())
        return with(maxFrameBytes = bytes)
    }

    /** This configuration with [hints] heard while a session waits to dial again. */
    @ExperimentalSansIoApi
    fun withRedialHints(hints: RedialHints): TransportConfig = with(redialHints = hints)

    /**
     * This configuration telling [observer] what every connection dialled or accepted with it does: connects (their phases
     * and their summary), ends, held steps, waits. Replaces the observer this had; compose several with `+`. Events are
     * delivered off every connection's loop and off the caller, in order, on one lane this call makes: a slow observer
     * loses events, counted as `Dropped`, and never slows a connection. With [Observer.None] (the default) nothing is
     * built or told.
     *
     * ```
     * val config = TransportConfig.Default.withObserver(log + metrics)
     * ```
     */
    @ExperimentalSansIoApi
    fun withObserver(observer: Observer): TransportConfig = with(observer = observer, watch = Watch.of(observer, ObserverDrains))

    /** This configuration reporting a dispatcher step as [StepHeld] as [slowStep] says. */
    fun withSlowStep(slowStep: SlowStep): TransportConfig = with(slowStep = slowStep)

    /**
     * This configuration with every connect and bind made on [network], a test's [SocketNetwork] such as `:socket-testkit`'s
     * `FakeNetwork`, in place of the operating system's.
     */
    fun withNetwork(network: SocketNetwork): TransportConfig = with(reach = Reach.Through(network))

    internal fun allocateClient(): ClientToServerSocket =
        when (val r = reach) {
            Reach.Os -> ClientSocket.allocate(this)
            is Reach.Through -> r.network.allocateClient(this)
        }

    internal fun allocateServer(): ServerSocket =
        when (val r = reach) {
            Reach.Os -> ServerSocket.allocate(this)
            is Reach.Through -> r.network.allocateServer(this)
        }

    /**
     * The TLS a connect completes ([withTls]), or null for plaintext ([withoutTls]). What a connected socket settled is
     * its own `tls`.
     */
    val tls: TlsConfig?
        get() =
            when (val now = security) {
                Security.Plain -> null
                is Security.Tls -> now.config
            }

    override fun equals(other: Any?): Boolean =
        other is TransportConfig &&
            bufferFactory == other.bufferFactory &&
            readPolicy == other.readPolicy &&
            writePolicy == other.writePolicy &&
            connectTimeout == other.connectTimeout &&
            tls == other.tls &&
            io == other.io &&
            nameResolution == other.nameResolution &&
            connectPacing == other.connectPacing &&
            heldBytes == other.heldBytes &&
            redialHints == other.redialHints &&
            maxFrameBytes == other.maxFrameBytes &&
            observer == other.observer &&
            slowStep == other.slowStep &&
            reachKey() == other.reachKey()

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
        h = 31 * h + io.hashCode()
        h = 31 * h + nameResolution.hashCode()
        h = 31 * h + connectPacing.hashCode()
        h = 31 * h + heldBytes.hashCode()
        h = 31 * h + redialHints.hashCode()
        h = 31 * h + maxFrameBytes
        h = 31 * h + observer.hashCode()
        h = 31 * h + slowStep.hashCode()
        return 31 * h + reachKey().hashCode()
    }

    override fun toString(): String =
        "TransportConfig(readPolicy=$readPolicy, writePolicy=$writePolicy, connectTimeout=$connectTimeout, " +
            "tls=${tls ?: "none"}, io=$io, nameResolution=$nameResolution, connectPacing=$connectPacing, " +
            "heldBytes=$heldBytes, redialHints=$redialHints, maxFrameBytes=$maxFrameBytes, " +
            "observer=$observer, slowStep=$slowStep, reach=${reachKey()})"

    companion object {
        /** 64 MiB: `Limits.Default.maxHeldBytes`. */
        const val DEFAULT_HELD_BYTES: Long = 64L shl 20

        /** Plaintext; reads bounded at 15 s, writes back-pressured, 15 s per connect attempt, the platform's resolver. */
        val Default: TransportConfig =
            TransportConfig(
                bufferFactory = BufferFactory.Default,
                readPolicy = ReadPolicy.Bounded(15.seconds),
                writePolicy = WritePolicy.UntilClosed,
                connectTimeout = 15.seconds,
                security = Security.Plain,
                io = IoTuning.Default,
                nameResolution = NameResolution.Platform,
                connectPacing = ConnectPacing.Staggered.RECOMMENDED,
                heldBytes = DEFAULT_HELD_BYTES,
                redialHints = RedialHints.None,
                maxFrameBytes = DEFAULT_MAX_FRAME_BYTES,
                observer = Observer.None,
                watch = Watch.Off,
                slowStep = SlowStep.Over(100.milliseconds),
                reach = Reach.Os,
            )
    }
}

/**
 * What a session's socket transport hears while it waits to dial again: [idle] returns at [until] on [clock], or earlier
 * when it told [redial] something worth dialing for (the network came back, or changed). [None] hears nothing: the
 * session redials on its plan alone. `socket-network`'s `TransportConfig.withNetworkMonitor()` is the one the library
 * ships. A one-off connect never reads it: it always dials and answers by its own timeout.
 */
@ExperimentalSansIoApi
fun interface RedialHints {
    suspend fun idle(
        clock: Clock,
        until: Nanos,
        redial: Redial,
    )

    /** [idle], and what it hears told to [watch]'s observer as well (socket-network's `NetworkChanged`). */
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
     * Read buffer size in bytes, 64 KiB by default: the most one read takes, and what a connection waiting on a read
     * holds (io_uring holds it while it waits; the JVM's owned loop only while bytes are being read). Never
     * SO_RCVBUF, which is the kernel's window and reached 2 MB a socket on Android. Measured 12-07: 16 KiB cut bulk
     * reads from 1438 to 405 MiB/s (4x the completions per byte), so it is not the default.
     */
    val readBufferSize: Int,
) {
    private fun with(
        options: Set<TcpOption> = this.options,
        receiveBuffer: KernelBuffer = this.receiveBuffer,
        sendBuffer: KernelBuffer = this.sendBuffer,
        readBufferSize: Int = this.readBufferSize,
    ): IoTuning = IoTuning(options, receiveBuffer, sendBuffer, readBufferSize)

    /** TCP_NODELAY on: small writes leave at once (WebSocket, MQTT, HTTP). */
    fun withNoDelay(): IoTuning = with(options = options + TcpOption.NoDelay)

    /** SO_KEEPALIVE on: the kernel probes an idle connection. */
    fun withKeepAlive(): IoTuning = with(options = options + TcpOption.KeepAlive)

    /** SO_REUSEADDR on. */
    fun withReuseAddress(): IoTuning = with(options = options + TcpOption.ReuseAddress)

    /** SO_RCVBUF of [bytes]. */
    fun withReceiveBuffer(bytes: Int): IoTuning = with(receiveBuffer = KernelBuffer.Bytes(bytes))

    /** SO_SNDBUF of [bytes]. */
    fun withSendBuffer(bytes: Int): IoTuning = with(sendBuffer = KernelBuffer.Bytes(bytes))

    /** Reads of at most [bytes] ([readBufferSize]). */
    fun withReadBufferSize(bytes: Int): IoTuning = with(readBufferSize = bytes)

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
        return 31 * h + readBufferSize
    }

    override fun toString(): String =
        "IoTuning(options=$options, receiveBuffer=$receiveBuffer, sendBuffer=$sendBuffer, readBufferSize=$readBufferSize)"

    companion object {
        /** No TCP option turned on, the kernel's own buffer sizes, reads of at most 64 KiB. */
        val Default: IoTuning = IoTuning(emptySet(), KernelBuffer.System, KernelBuffer.System, 64 * 1024)
    }
}

/** A TCP socket option [IoTuning] can turn on. */
enum class TcpOption {
    /** TCP_NODELAY: Nagle's algorithm off. */
    NoDelay,

    /** SO_KEEPALIVE. */
    KeepAlive,

    /** SO_REUSEADDR. */
    ReuseAddress,
}

/** The size of a kernel socket buffer: the system's ([System]), or [Bytes]. */
sealed interface KernelBuffer {
    /** Left as the system sizes it. */
    data object System : KernelBuffer

    /** Set to [size] bytes; the kernel may round or cap it. */
    @ConsistentCopyVisibility
    data class Bytes internal constructor(
        val size: Int,
    ) : KernelBuffer
}
