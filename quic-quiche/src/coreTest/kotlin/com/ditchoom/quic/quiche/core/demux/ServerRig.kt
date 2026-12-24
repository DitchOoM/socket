package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.Clocks
import com.ditchoom.io.loop.Counter
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.notPolledRef
import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.io.loop.pool.MemoryHold
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConfig
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.conn.Conn
import com.ditchoom.quic.quiche.core.conn.FlightSize
import com.ditchoom.quic.quiche.core.conn.Ledgers
import com.ditchoom.quic.quiche.core.loop.Endpoint
import com.ditchoom.quic.quiche.core.loop.OwnBatch
import com.ditchoom.quic.quiche.core.loop.Readiness
import com.ditchoom.quic.quiche.core.loop.ReceiveRest
import com.ditchoom.quic.quiche.core.loop.Route
import com.ditchoom.quic.quiche.core.observe.LoopEnd
import com.ditchoom.quic.quiche.core.observe.ServerCounts
import com.ditchoom.quic.quiche.core.observe.ServerFacts
import com.ditchoom.quic.quiche.core.ready.SocketRefs
import com.ditchoom.quic.quiche.core.sched.CallerLanes
import com.ditchoom.quic.quiche.core.sched.CallerSend
import com.ditchoom.quic.quiche.core.sched.Entrant
import com.ditchoom.quic.quiche.core.sched.SendPort
import com.ditchoom.quic.quiche.core.testing.CoreTestRules
import com.ditchoom.quic.quiche.core.testing.FakePoller
import com.ditchoom.quic.quiche.core.testing.FixtureGiveBack
import com.ditchoom.quic.quiche.core.testing.RecordingSink
import com.ditchoom.quic.quiche.core.testing.RecordingWork
import com.ditchoom.quic.quiche.core.testing.SyncList
import com.ditchoom.quic.quiche.core.testing.VirtualClock
import com.ditchoom.quic.quiche.core.testing.loopOver
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.testing.testLoopMemory
import com.ditchoom.quic.quiche.core.udp.ArrivedOn
import com.ditchoom.quic.quiche.core.udp.BatchCapability
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.ReceiveBatchResult
import com.ditchoom.quic.quiche.core.udp.ReceiveBuffer
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SendBatchResult
import com.ditchoom.quic.quiche.core.udp.SocketClosed
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.core.udp.UdpError
import com.ditchoom.sansio.PassCounter
import com.ditchoom.sansio.SystemEntropy
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.udp.EncodedSockAddr
import kotlinx.coroutines.Runnable
import kotlin.concurrent.Volatile

/** A socket whose kernel buffer holds [kernelBuffer] datagrams: one that arrives at a full buffer is lost and counted. */
internal class BoundedIo(
    private val kernelBuffer: Int,
) : DatagramBatchIo {
    class Arrival(
        val bytes: ByteArray,
        val from: PathKey,
    )

    class Sent(
        val bytes: ByteArray,
        val target: SendTarget,
    )

    override val capability: BatchCapability = BatchCapability.OneByOne
    private val waiting = ArrayDeque<Arrival>()
    val sent = ArrayList<Sent>()

    /** What happened to the socket, in order: each datagram sent, and its close. */
    val events = SyncList<String>()
    var kernelDrops = 0
        private set

    fun arrive(
        bytes: ByteArray,
        from: PathKey,
    ) {
        if (waiting.size >= kernelBuffer) kernelDrops++ else waiting.addLast(Arrival(bytes, from))
    }

    /** Runs at each send, on the sending thread: a test holds a caller inside its connection here. */
    @Volatile
    var onSend: () -> Unit = {}

    /** While set, the socket's send buffer is full: a send takes nothing. */
    var sendBufferFull = false

    override fun send(batch: SendBatch): SendBatchResult {
        onSend()
        if (sendBufferFull) return SendBatchResult.Partial(0, UdpError.WouldBlock)
        for (n in 0 until batch.pending) {
            val storage = batch.storage.owner
            storage.setLimit(batch.offsetOf(n) + batch.lengthOf(n))
            storage.position(batch.offsetOf(n))
            sent.add(Sent(storage.readByteArray(batch.lengthOf(n)), batch.targetOf(n)))
            events.add(if (events.contains(CLOSED)) "$SENT after close" else SENT)
        }
        return SendBatchResult.AllTaken
    }

    /** Runs at each read: a test moves its clock here, as a read that takes time does. */
    var onRead: () -> Unit = {}

    /** Datagrams the socket holds that the server has not read. */
    val unread: Int get() = waiting.size

    /** While set, each read that takes something says that the io holds more, which no poller reports. */
    var holdsBacklog = false

    /** While set, a read fails with it, after what it took. */
    var failsWith: ReceiveBatchResult.Failed? = null

    override fun receive(into: ReceiveBatch): ReceiveBatchResult {
        onRead()
        var got = 0
        while (waiting.isNotEmpty()) {
            val buffer = into.take()
            if (buffer !is ReceiveBuffer) break
            val arrival = waiting.removeFirst()
            val memory = buffer.bytes.owner
            memory.resetForWrite()
            memory.writeBytes(arrival.bytes)
            into.received(buffer, arrival.bytes.size, arrival.from, ArrivedOn.Unreported)
            got++
        }
        return failsWith ?: when {
            got == 0 -> ReceiveBatchResult.Nothing
            holdsBacklog -> ReceiveBatchResult.GotWithBacklog
            else -> ReceiveBatchResult.Got
        }
    }

    override fun probe(): SocketProbe = SocketProbe.Open

    override fun close(): SocketClosed {
        events.add(CLOSED)
        return SocketClosed
    }

    companion object {
        const val SENT = "sent"
        const val CLOSED = "closed"
    }
}

/**
 * A server's demux on a loop with no thread, over [api], a bounded fake socket and virtual time: what a serve builds,
 * with the edge replaced by a recording sink per accepted connection.
 */
internal class ServerRig(
    val api: QuicheApi = StubQuicheApi(),
    bounds: AdmissionBounds = AdmissionBounds.Default,
    backlog: Int = 64,
    kernelBuffer: Int = Int.MAX_VALUE,
    val tokens: Tokens = Tokens.None,
    /** Lanes for threads other than the loop: with none, no caller ever enters a connection. */
    lanes: Int = 0,
    /** Peers whose address the server cannot encode: an Initial from one is refused at admission. */
    unencodable: Set<PathKey> = emptySet(),
    /** The key the server derives its stateless reset tokens from. */
    key: ResetKey = ResetKey.PerServer,
    /** Who the server's facts are told to: nobody unless a test watches. */
    observe: Watch = Watch.Off,
    /** What the loop is given to watch its sockets with: [poller], unless a test puts another behind it. */
    watchedBy: (FakePoller) -> Poller = { it },
    /** Whether the line of connections waiting for an accept has a place: a rig has no accept, so a test says. */
    line: AcceptRoom = AcceptRoom { LineRoom.Free },
) {
    private val resets = ResetTokens(key, SystemEntropy.shared)

    val clock = VirtualClock()
    val io = BoundedIo(kernelBuffer)
    val poller = FakePoller()
    val loop = loopOver(watchedBy(poller), clock)
    val counts = ServerCounts(ServerFacts.of(observe, Where.Server(LOCAL.port), PassCounter()))
    val sinks = ArrayList<RecordingSink>()

    /** Every connection accepted, in order. */
    val conns = ArrayList<Conn>()

    /** Who was accepted, in order: each one's id is what a short header names. */
    val accepted = ArrayList<AcceptedPeer>()
    val socket =
        SendPort(
            io,
            loop.port,
            if (lanes == 0) {
                CallerLanes.None
            } else {
                CallerLanes.Of(FixedPool(lanes) { CallerSend(it, SendBatch(nativeBytes(8 * 1500), BatchLimits(8, 1500), it + 1)) })
            },
            RecordingWork(),
            loop.counts,
            loop.callerCounts,
        )
    private val local = sockAddr()
    private val parts =
        ServerParts(
            CoreTestRules,
            BufferPool.io,
            FlightSize(records = 64),
            testLoopMemory(arenaBytes = 8 * 1024),
            loop.port,
            socket,
            clock,
            loop.time,
            Entrant.loopTurn(loop.id, 1),
            QuicheConfig(1L),
            local,
            LOCAL,
            Clocks.System,
            ledgers = Ledgers(),
        )
    private val hooks =
        ServerHooks(
            encode = { if (it in unencodable) Encoding.Unencodable else Encoding.Encoded(sockAddr()) },
            open = { peer, build ->
                accepted += peer
                val sink = RecordingSink()
                sinks += sink
                Opened(
                    build
                        .build(
                            sink,
                            com.ditchoom.quic.quiche.trace.TraceCapture.Off,
                            com.ditchoom.quic.session
                                .QuicSessionId("rig"),
                        ).also {
                            conns +=
                                it
                        },
                    WaitingBytes(Counter()),
                    Runnable { },
                )
            },
        )
    val admission =
        Admission(
            api,
            bounds,
            InitialBacklog(backlog) { ChunkMade.Made(nativeBytes(InitialBacklog.CHUNK_BYTES)) },
            EarlyHold { ChunkMade.Made(nativeBytes(EarlyHold.BYTES)) },
            parts,
            hooks,
            MemoryHold<LoopEnd>(Runnable { }),
            SystemEntropy.shared,
            resets,
            counts,
            (tokens as? Tokens.Of)?.validation ?: AddressValidation.Off,
        )
    val demux =
        Demux(
            admission,
            line,
            Stateless(api, tokens, SystemEntropy.shared, resets, LOCAL, counts),
            DemuxScratch(nativeBytes(DemuxScratch.FIELDS_BYTES), nativeBytes(256), nativeBytes(256), nativeBytes(16)),
            loop.port,
            clock,
            counts,
            CoreTestRules.close,
        )
    val endpoint =
        Endpoint(
            SocketRefs(notPolledRef(), notPolledRef()),
            io,
            socket,
            Route.Demux(
                demux,
                OwnBatch(SendBatch(nativeBytes(64 * 1500), BatchLimits(64, 1500))),
                ReceiveRest(loop.port, counts::receiveRests),
            ),
            Runnable { },
            Readiness.EveryPass,
        )

    init {
        loop.attach(endpoint)
        // The connections the rig accepted take pooled runs: ended with the test, which gives them back.
        FixtureGiveBack.register { close() }
    }

    /** Stops the server as a serve's stop does: every connection it still lists ends and is let go, so what each holds goes back. */
    fun close() {
        demux.endAll(com.ditchoom.quic.quiche.core.life.ConnEnd.ServerClosed)
    }

    fun pass(at: Long = clock.at.value): com.ditchoom.io.loop.NextDue {
        clock.at = Nanos(at)
        return loop.pass(Nanos(at))
    }

    private fun sockAddr(): EncodedSockAddr {
        val bytes = nativeBytes(16)
        return EncodedSockAddr(bytes.owner, bytes.address, 16)
    }

    companion object {
        val LOCAL = PathKey(family = 4, port = 443, hi = 0L, lo = 0x7F000001L)

        fun peer(n: Int) = PathKey(family = 4, port = 1000 + n, hi = 0L, lo = 0x7F000001L)

        /** A client Initial of [size] bytes naming [version], whose destination id is [dcid]: a header quiche parses. */
        fun initial(
            dcid: ByteArray,
            version: Int = 1,
            size: Int = 1_200,
        ): ByteArray {
            val out = ByteArray(size)
            var at = 0

            fun put(byte: Int) {
                out[at++] = byte.toByte()
            }
            put(0xC0)
            for (shift in intArrayOf(24, 16, 8, 0)) put(version shr shift)
            put(dcid.size)
            for (b in dcid) put(b.toInt())
            put(8)
            repeat(8) { put(7) }
            put(0)
            val payload = size - at - 2
            put(0x40 or (payload shr 8))
            put(payload)
            return out
        }

        /** A [size]-byte short-header datagram addressed to the 16-byte id whose halves are [c0] and [c1]. */
        fun short(
            c0: Long,
            c1: Long,
            size: Int = 40,
        ): ByteArray =
            ByteArray(size).also { out ->
                out[0] = 0x40
                for (i in 0 until 8) {
                    out[1 + i] = (c0 shr (56 - 8 * i)).toByte()
                    out[9 + i] = (c1 shr (56 - 8 * i)).toByte()
                }
            }
    }
}
