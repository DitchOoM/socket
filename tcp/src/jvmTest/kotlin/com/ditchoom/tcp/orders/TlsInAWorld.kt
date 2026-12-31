@file:OptIn(
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
    InternalSocketApi::class,
)

package com.ditchoom.tcp.orders

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.ChunkedSends
import com.ditchoom.io.Clocks
import com.ditchoom.io.Deadline
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.chunk.Leases
import com.ditchoom.io.chunk.WriteRoute
import com.ditchoom.io.chunk.erased
import com.ditchoom.io.read
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.testkit.orders.World
import com.ditchoom.tcp.CloseNotifyEnd
import com.ditchoom.tcp.ConnectionPort
import com.ditchoom.tcp.NetworkTime
import com.ditchoom.tcp.PlatformTcpListener
import com.ditchoom.tcp.SocketNetwork
import com.ditchoom.tcp.TcpClientConnection
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.TcpReads
import com.ditchoom.tcp.TlsRecords
import com.ditchoom.tcp.TrustAll
import com.ditchoom.tcp.handshakeEngines
import com.ditchoom.tcp.plaintextsOf
import com.ditchoom.tcp.seal
import com.ditchoom.tcp.testServerTlsContext
import com.ditchoom.tcp.translateRead
import com.ditchoom.testkit.FakeTcpConnection
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.DialRoute
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.ScopedSends
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.tls.Tls
import kotlinx.coroutines.CoroutineDispatcher
import java.nio.ByteBuffer
import java.security.Provider
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import kotlin.time.Duration

/** Whose engine our side seals with, and the version both speak. */
internal class TlsKind(
    val version: String,
    private val provider: Provider? = null,
) {
    fun engine(): SSLEngine {
        val context = if (provider == null) SSLContext.getInstance("TLS") else SSLContext.getInstance("TLS", provider)
        return context.apply { init(null, arrayOf(TrustAll), null) }.createSSLEngine("localhost", 443)
    }

    override fun toString(): String = "$version ${provider?.name ?: "JDK"}"
}

/**
 * TLS connections of the library in a [world]: two real engines each, ours behind the library's own record layer, reads and sends, over a
 * socket in memory. The handshake is over when a dial answers. The peer is played by the world: [onDial] is told of each connection.
 */
internal class TlsInAWorld(
    private val world: World,
    private val turns: CoroutineDispatcher,
    private val kind: TlsKind,
    private val onDial: (TlsPeer) -> Unit,
) : SocketNetwork {
    val clocks =
        Clocks(
            world.clock,
            object : kotlin.time.Clock {
                override fun now() = kotlin.time.Instant.fromEpochMilliseconds(world.clock.now().raw / 1_000_000)
            },
        )
    var dials = 0
        private set

    override fun time(): NetworkTime = NetworkTime.Simulated(clocks, turns)

    override fun allocateServer(config: TcpConfig): PlatformTcpListener = throw UnsupportedOperationException()

    override fun allocateClient(
        config: TcpConfig,
        route: DialRoute,
    ): TcpClientConnection = Connection(config)

    private inner class Connection(
        private val config: TcpConfig,
        private val raw: FakeTcpConnection = FakeTcpConnection(),
    ) : FakeTcpConnection(config.readPolicy, config.writePolicy, clocks),
        TcpClientConnection {
        private lateinit var records: TlsRecords
        private lateinit var peer: TlsPeer
        private var closed = false

        override suspend fun open(to: Dial) {
            val ours = kind.engine()
            val theirs = testServerTlsContext().createSSLEngine()
            ours.useClientMode = true
            theirs.useClientMode = false
            ours.enabledProtocols = arrayOf(kind.version)
            handshakeEngines(ours, theirs)
            records =
                TlsRecords(
                    ours,
                    rawRead = { room, _ -> readRaw(room.room()) },
                    rawWrite = { from, _ ->
                        val bytes = ByteArray(from.byteBuffer.remaining()).also { from.byteBuffer.get(it) }
                        peer.gets(bytes)
                        bytes.size
                    },
                    clock = clocks.monotonic,
                    bufferFactory = BufferFactory.managed(),
                    plaintexts = plaintextsOf(BufferFactory.managed()),
                    ciphertextBytes = 1 shl 15,
                    answerWithin = Duration.INFINITE,
                    startAnswer = { throw UnsupportedOperationException() },
                )
            peer = TlsPeer(++dials, ours, theirs, raw, records)
            onDial(peer)
        }

        private suspend fun readRaw(into: BaseJvmBuffer): Int {
            val chunk = nextRaw()
            val n = chunk.remaining()
            check(n <= into.byteBuffer.remaining()) { "a chunk larger than the room" }
            repeat(n) { into.byteBuffer.put(chunk.readByte()) }
            return n
        }

        private suspend fun nextRaw(): ReadBuffer {
            val copy = BufferFactory.managed().allocate(ROOM)
            var ended: Any = Unit
            raw.read(Deadline.UntilClosed) { readInto(copy) }.fold({ }, { ended = it })
            if (ended != Unit) {
                throw TransportException(if (closed) ClosedFault.Closed else TransportFailure.Closed.EndOfStream)
            }
            copy.resetForRead()
            return copy
        }

        override val tls: Tls get() = Tls.None

        private val reads =
            TcpReads(
                object : ChunkReads {
                    override suspend fun next(deadline: Duration): Any {
                        if (closed) throw TransportException(ClosedFault.Closed)
                        return translateRead { records.unwrap(deadline) }
                            .also { read -> if (read.fold({ false }, { it is End })) peer.pumpTold = true }
                            .erased()
                    }

                    override fun giveBack(bytes: ReadBuffer) = records.giveBack(bytes)

                    override fun handOver(bytes: ReadBuffer) = null
                },
                Leases,
                config.maxFrameBytes,
                clocks.monotonic,
                config.bufferFactory,
            )

        override val scopedReads: ScopedReads get() = reads

        override val scopedSends: ChunkedSends =
            ScopedSends(
                object : WriteRoute {
                    @OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)
                    override val clock: Clock get() = clocks.monotonic

                    override suspend fun write(
                        bytes: ReadBuffer,
                        deadline: Duration,
                    ) {
                        if (closed) throw TransportException(ClosedFault.Closed)
                        val copy = BufferFactory.managed().allocate(ROOM)
                        copy.write(bytes)
                        copy.resetForRead()
                        records.wrap(copy.unwrapFully() as BaseJvmBuffer, deadline)
                    }

                    override suspend fun writeGroup(
                        buffers: List<ReadBuffer>,
                        deadline: Duration,
                    ) = buffers.forEach { write(it, deadline) }
                },
                reads,
                worker = turns,
            ) { config.bufferFactory }

        override val isOpen: Boolean get() = ::records.isInitialized && !closed

        override suspend fun closeWrite(): Outcome<Unit, TransferFailed> {
            when (records.sendCloseNotify(Duration.INFINITE)) {
                CloseNotifyEnd.Sent, CloseNotifyEnd.AlreadySent -> Unit
                else -> error("the goodbye was cut")
            }
            return Outcome.ok(Unit)
        }

        override suspend fun close() = end()

        override fun abort() = end()

        private fun end() {
            if (closed) return
            closed = true
            raw.finish()
            reads.close()
        }

        override suspend fun localPort(): ConnectionPort = raw.localPort()

        override suspend fun remotePort(): ConnectionPort = raw.remotePort()
    }

    private companion object {
        val ROOM = (1 shl 15).bytes
    }
}

/** The peer of connection [number]: its engine, what it was sent, and what it can do next. */
internal class TlsPeer(
    val number: Int,
    val oursEngine: SSLEngine,
    private val engine: SSLEngine,
    private val socket: FakeTcpConnection,
    private val records: TlsRecords,
) {
    /** Whether a read of our connection has answered its end, which is what whoever reads it, the pump, knows. */
    var pumpTold = false

    /** What our record layer keeps of the peer's direction: no accessor of it exists, since nothing in the library asks. */
    val recordsSayOpen: Boolean
        get() {
            val kept =
                TlsRecords::class.java
                    .getDeclaredField("inbound")
                    .apply { isAccessible = true }
                    .get(records) as AtomicReference<*>
            return kept.get().toString() == "Open"
        }

    private val heard = StringBuilder()

    /** Everything it was sent so far, opened. */
    val text: String get() = heard.toString()

    fun gets(sealed: ByteArray) {
        val wire = ByteBuffer.wrap(sealed)
        val plain = ByteBuffer.allocate(1 shl 15)
        while (wire.hasRemaining() && engine.unwrap(wire, plain).bytesConsumed() > 0) Unit
        plain.flip()
        heard.append(Charsets.UTF_8.decode(plain))
    }

    fun says(text: String) = arrives(seal(engine, text))

    /** close_notify, then its side of the socket. */
    fun closes() {
        engine.closeOutbound()
        arrives(seal(engine, ""))
        socket.finish()
    }

    private fun arrives(bytes: ByteArray) = socket.enqueue(BufferFactory.managed().wrap(bytes))
}
