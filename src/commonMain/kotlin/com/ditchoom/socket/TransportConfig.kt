package com.ditchoom.socket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.outcome.Limit
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LimitOutOfRange
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Redial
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
 * - [redialHints]: what a session's transport hears while it waits to dial again ([RedialHints]); `socket-network`'s
 *   `withNetworkMonitor()` sets it. A one-off connect never reads it.
 */
@OptIn(ExperimentalSansIoApi::class)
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
) {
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
    fun withNoDelay(): TransportConfig = with(io = io.copy(tcpNoDelay = true))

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

    /** This configuration with [hints] heard while a session waits to dial again. */
    @ExperimentalSansIoApi
    fun withRedialHints(hints: RedialHints): TransportConfig = with(redialHints = hints)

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
            redialHints == other.redialHints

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
        return 31 * h + redialHints.hashCode()
    }

    override fun toString(): String =
        "TransportConfig(readPolicy=$readPolicy, writePolicy=$writePolicy, connectTimeout=$connectTimeout, " +
            "tls=${tls ?: "none"}, io=$io, nameResolution=$nameResolution, connectPacing=$connectPacing, " +
            "heldBytes=$heldBytes, redialHints=$redialHints)"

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
                io = IoTuning(),
                nameResolution = NameResolution.Platform,
                connectPacing = ConnectPacing.Staggered.RECOMMENDED,
                heldBytes = DEFAULT_HELD_BYTES,
                redialHints = RedialHints.None,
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
 * Platform I/O tuning + TCP socket options, injected rather than read from a process-global object.
 *
 * TCP knobs ([tcpNoDelay], [keepAlive], buffer sizes) and io_uring knobs ([ioQueueDepth] …) and
 * the codec encode-sizing fallback ([defaultBufferSize]) all live here, threaded through
 * [TransportConfig] rather than mutated on a process-global object.
 */
data class IoTuning(
    /** TCP socket option (ex-SocketOptions): disable Nagle's algorithm for low-latency sends. */
    val tcpNoDelay: Boolean? = null,
    /** Enable SO_REUSEADDR. */
    val reuseAddress: Boolean? = null,
    /** Enable TCP keep-alive. */
    val keepAlive: Boolean? = null,
    /** SO_RCVBUF size in bytes. */
    val receiveBuffer: Int? = null,
    /** SO_SNDBUF size in bytes. */
    val sendBuffer: Int? = null,
    /** io_uring knob (ex-PlatformSocketConfig): size of the I/O submission queue (Linux SQ/CQ depth). */
    val ioQueueDepth: Int = 1024,
    /** Maximum retries when the I/O queue is full. */
    val ioQueueRetries: Int = 10,
    /** Base delay between retries when the I/O queue is full (exponential backoff). */
    val ioRetryDelay: Duration = 1.milliseconds,
    /**
     * Read buffer size in bytes, 64 KiB by default: the most one read takes, and what a connection waiting on a read
     * holds (io_uring holds it while it waits; the JVM's owned loop only while bytes are being read). Never
     * SO_RCVBUF, which is the kernel's window and reached 2 MB a socket on Android. Measured 12-07: 16 KiB cut bulk
     * reads from 1438 to 405 MiB/s (4x the completions per byte), so it is not the default.
     */
    val readBufferSize: Int = 64 * 1024,
    /**
     * Codec encode-sizing fallback (ex-ConnectionOptions.defaultBufferSize): allocation size for the
     * codec send path when [com.ditchoom.buffer.codec.WireSize.Unknown] is reported (variable-length).
     */
    val defaultBufferSize: Int = 8192,
)
