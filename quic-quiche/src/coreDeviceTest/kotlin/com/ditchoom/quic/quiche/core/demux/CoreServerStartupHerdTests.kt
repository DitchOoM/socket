package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.buffer.writeBytes
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.QUIC_ISSUED_CONN_ID_LEN
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.encodeAlpnList
import com.ditchoom.quic.quiche.ApiQuicConfigCalls
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.StreamRecvResult
import com.ditchoom.quic.quiche.applyQuicOptions
import com.ditchoom.quic.quiche.clearThreadVirtualTime
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.edge.CoreServer
import com.ditchoom.quic.quiche.core.edge.LoopDriver
import com.ditchoom.quic.quiche.core.edge.acceptStream
import com.ditchoom.quic.quiche.core.edge.addressOf
import com.ditchoom.quic.quiche.core.edge.coreServe
import com.ditchoom.quic.quiche.core.edge.coreTestOptions
import com.ditchoom.quic.quiche.core.edge.coreTlsConfig
import com.ditchoom.quic.quiche.core.edge.eachConnection
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.udp.ArrivedOn
import com.ditchoom.quic.quiche.core.udp.BatchCapability
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.ReceiveBatchResult
import com.ditchoom.quic.quiche.core.udp.ReceiveBuffer
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SendBatchResult
import com.ditchoom.quic.quiche.core.udp.SocketClosed
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.core.udp.toPathKey
import com.ditchoom.quic.quiche.loadQuicheApi
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.quiche.setThreadVirtualTimeNanos
import com.ditchoom.quic.quiche.testScid
import com.ditchoom.quic.quiche.toNativeSockAddr
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import org.junit.Rule
import java.net.InetSocketAddress
import java.nio.Buffer
import java.nio.ByteBuffer
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A start-up herd, run on virtual time: a thousand clients start their handshake in the same instant against a server
 * whose network is in memory, and the server's loop is driven one pass at a time. Every handshake must complete before
 * any client's idle timeout, which is nothing a scheduler, a socket or a machine's speed can change.
 */
class CoreServerStartupHerdTests {
    @get:org.junit.Rule
    val noLeak: org.junit.rules.TestRule = NoServerLoopLeft()

    @Test
    fun aThousandClientsThatStartTogetherAllCompleteTheirHandshakesBeforeTheirIdleTimeout() =
        herd(kernelBuffer = Int.MAX_VALUE, wave = Int.MAX_VALUE)

    /**
     * The same herd against a kernel receive buffer of 200 datagrams, which is what an emulator grants however much the
     * server asks for: the clients send in waves of 200 Initials with one server pass between waves, and a datagram that
     * arrives at a full buffer is dropped as a kernel would. A server that leaves what it did not admit in the socket
     * lets the buffer overflow and loses Initials, whose clients then retransmit on a doubling timeout.
     */
    @Test
    fun aThousandClientsStartingTogetherAllCompleteTheirHandshakesThroughAKernelBufferOfTwoHundredDatagrams() =
        herd(kernelBuffer = 200, wave = 200)

    /**
     * One established connection keeps asking the server to echo while a thousand others start: each of its round trips
     * ends at the virtual instant its request was sent, so nothing an established connection asks waits behind the herd
     * for a later tick of the clock.
     */
    @Test
    fun anEstablishedConnectionIsAnsweredWithinThePassItAsksInWhileAThousandStart() =
        herd(kernelBuffer = Int.MAX_VALUE, wave = Int.MAX_VALUE, echo = true)

    /**
     * The rig's own check: with no herd at all, an established connection's echo also ends at the virtual instant it
     * was asked in. The handlers run on the server's handler threads, so the rig has to wait for the handler's answer
     * before it lets the clock move on.
     */
    @Test
    fun anIdleConnectionsEchoTakesNoVirtualTime() = herd(kernelBuffer = Int.MAX_VALUE, wave = Int.MAX_VALUE, echo = true, herdSize = 0)

    /**
     * A server with a thousand established connections shuts down: every client receives the server's CONNECTION_CLOSE
     * with no error, no close is left unsent at the drain bound, and the server lets go of every connection and route.
     */
    @Test
    fun aServerShuttingDownWithAThousandConnectionsSendsEachItsCloseAndLetsGoOfEveryRoute() =
        herd(kernelBuffer = Int.MAX_VALUE, wave = Int.MAX_VALUE) { server, network, clients, now ->
            val closing = async { server.close() }
            yield()
            // The drain waits for a deadline on the harness's clock: let that clock run while the loop does, and keep the time it took.
            val closeBegan = network.now
            network.startTicking()
            server.loop.run()
            network.ticking = false
            closing.await()
            println(
                "[startup herd] the close of a server with $CLIENTS finished connections took ${(network.now - closeBegan) / MILLI} virtual ms",
            )
            val replies = network.toClients.toList()
            network.toClients.clear()
            val factory = BufferFactory.Default
            for (reply in replies) {
                val client = clients.first { it.path == reply.path }
                val bytes = factory.allocate(reply.bytes.size.bytes).apply { writeBytes(reply.bytes) }
                api().connRecv(client.conn, addressOf(bytes), reply.bytes.size, client.recvInfo)
                bytes.freeNativeMemory()
            }
            val told = clients.count { api().connPeerError(it.conn) == com.ditchoom.quic.QuicError.NoError }
            assertEquals(CLIENTS, told, "clients that read the server's CONNECTION_CLOSE with no error, at ${(now - START) / MILLI} ms")
            assertEquals(0L, server.counts.closesUnsettled, "closes still with a thread inside at the drain bound")
            assertEquals(0, server.parts.connections, "connections the stopped server still routes to")
        }

    private fun api() = loadQuicheApi()

    private fun herd(
        kernelBuffer: Int,
        wave: Int,
        echo: Boolean = false,
        herdSize: Int = CLIENTS,
        afterHandshakes: suspend kotlinx.coroutines.CoroutineScope.(
            CoreServer,
            MemoryNetwork,
            List<Client>,
            Long,
        ) -> Unit = { _, _, _, _ -> },
    ) = recordedBlocking {
        val api = loadQuicheApi()
        val factory = BufferFactory.Default
        val network = MemoryNetwork(kernelBuffer)
        val server =
            coreServe(
                mismatch = MismatchResponse.Fail,
                bind = InetSocketAddress("127.0.0.1", 0).toPathKey(),
                tls = coreTlsConfig(),
                options = coreTestOptions,
                factory = factory,
                api = api,
                readPolicy = Deadline.Within(10.seconds),
                writePolicy = Deadline.Within(10.seconds),
                wrapIo = { network },
                clock = LoopClock { Nanos(network.reading()) },
                driver = LoopDriver.Caller,
                stack = testNetStack,
                config = ServerConfig(clocks = realClock.clocks),
            )
        val serverAddress = InetSocketAddress("127.0.0.1", server.port)
        val peer = serverAddress.toNativeSockAddr(factory)
        val config = api.configNew(1)
        encodeAlpnList(
            coreTestOptions.applicationProtocols,
            factory,
        ).let { api.configSetApplicationProtos(config, addressOf(it), it.remaining()) }
        applyQuicOptions(coreTestOptions, ApiQuicConfigCalls(api, config), QuicRole.Client)
        val serverName =
            factory.allocate(10.bytes).apply {
                writeText("localhost")
                writeByte(0)
                resetForRead()
            }
        val out = factory.allocate(MAX_DATAGRAM.bytes)
        val outView = (out.unwrapFully() as BaseJvmBuffer).byteBuffer
        val sendInfo = api.sendInfoNew()

        fun newClient(i: Int): Client {
            run {
                val local = InetSocketAddress("127.0.0.1", FIRST_PORT + i)
                val localNative = local.toNativeSockAddr(factory)
                network.now = START
                api.setThreadVirtualTimeNanos(START)
                val scid = testScid(factory, Random(i))
                val conn =
                    api.connect(
                        addressOf(serverName),
                        9,
                        addressOf(scid),
                        QUIC_ISSUED_CONN_ID_LEN,
                        localNative.address,
                        localNative.length,
                        peer.address,
                        peer.length,
                        config,
                    )
                return Client(
                    i,
                    local.toPathKey(),
                    conn,
                    api.recvInfoNew(peer.address, peer.length, localNative.address, localNative.length),
                )
            }
        }
        val clients = List(herdSize) { newClient(it) }
        // The probe is one more client, outside the herd's counts: it starts first and asks the server to echo during the herd.
        val probe = if (echo) newClient(CLIENTS) else null // a port no herd client uses
        val driven = if (probe == null) clients else clients + probe
        val herdAt = if (echo) START + HERD_DELAY else START
        val pingText =
            factory.allocate(4.bytes).apply {
                writeText("ping")
                resetForRead()
            }
        val echoed = factory.allocate(64.bytes)
        var pings = 0
        var pingAt = -1L
        var slowestEcho = 0L
        // One signal per answer the handler has written: the rig waits for exactly that, wherever the handler runs.
        val answers = Channel<Unit>(Channel.UNLIMITED)
        var awaiting = false
        val serving =
            if (!echo) {
                null
            } else {
                launch {
                    server.eachConnection { connection ->
                        launch {
                            try {
                                while (true) {
                                    val stream = connection.acceptStream()
                                    val request = StringBuilder()
                                    while (true) {
                                        when (val chunk = stream.read(ECHO_DEADLINE) { it.readText(it.remaining()) }) {
                                            is ScopedReadResult.Data<*> -> request.append(chunk.value)
                                            ScopedReadResult.End, ScopedReadResult.Reset -> break
                                        }
                                    }
                                    val reply =
                                        factory.allocate(8.bytes).apply {
                                            writeText("ack:" + request.length)
                                            resetForRead()
                                        }
                                    stream.writeFullyAndShutdownSend(reply, ECHO_DEADLINE)
                                    answers.trySend(Unit)
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (ended: Exception) {
                                // swallowed-cause-ok: the handler ends with its connection at the end of the run; the test asserts on the probe
                                ended.message
                            }
                        }
                    }
                }
            }
        val byPath = driven.associateBy { it.path }
        try {
            var now = START
            var lastSample = -1L
            val end = START + OBSERVED.inWholeNanoseconds
            while (now <= end && (clients.any { it.state == State.Handshaking } || (probe != null && pings < PROBE_ECHOES))) {
                network.now = now
                api.setThreadVirtualTimeNanos(now)
                var next = Long.MAX_VALUE
                var rounds = 0
                var sent = 0
                do {
                    if (probe != null && probe.state == State.Established && pingAt < 0 && pings < PROBE_ECHOES && now >= herdAt) {
                        pingText.resetForRead()
                        api.connStreamSend(probe.conn, QuicStreamId(4L * pings), addressOf(pingText), 4, true)
                        pingAt = now
                    }
                    for (client in driven) {
                        // The herd waits for the probe to be established; the probe does not wait for the herd.
                        if (client !== probe && now < herdAt) continue
                        // An established client still owes the server its Finished: until the server has it, the server counts the
                        // handshake as unfinished. Only a closed client is left alone.
                        if (client.state == State.Closed) continue
                        val due = api.connTimeoutNanos(client.conn)
                        if (due == 0L) api.connOnTimeout(client.conn)
                        while (true) {
                            val length = api.connSend(client.conn, addressOf(out), MAX_DATAGRAM, sendInfo)
                            if (length <= 0) break
                            if (isInitial(outView.get(0))) client.initials.add(now)
                            network.arrive(Datagram(client.path, ByteArray(length).also { outView.duplicate().get(it, 0, length) }))
                            if (++sent % wave == 0) server.loop.pass(Nanos(now))
                        }
                    }
                    val pending = network.toServer.isNotEmpty()
                    do {
                        val due = server.loop.pass(Nanos(now))
                        due.fold(none = {}, due = { next = minOf(next, it) })
                    } while (network.toServer.isNotEmpty())
                    if (echo) {
                        // The handler may run on another thread than this one: the clock waits for its answer, which the next pass sends.
                        if (pingAt >= 0 && !awaiting) {
                            awaiting = true
                            // The write completes inside a pass, so the passes go on until the handler says it wrote; the outer limit is the clock.
                            while (answers.tryReceive().isFailure) {
                                yield()
                                server.loop.pass(Nanos(now))
                            }
                        }
                        server.loop.pass(Nanos(now))
                    }
                    val replies = network.toClients.toList()
                    network.toClients.clear()
                    for (reply in replies) {
                        val client = byPath.getValue(reply.path)
                        val bytes = factory.allocate(reply.bytes.size.bytes).apply { writeBytes(reply.bytes) }
                        api.connRecv(client.conn, addressOf(bytes), reply.bytes.size, client.recvInfo)
                        bytes.freeNativeMemory()
                    }
                    if (probe != null && pingAt >= 0) {
                        val read = api.connStreamRecv(probe.conn, QuicStreamId(4L * pings), addressOf(echoed), 64)
                        if (read is StreamRecvResult.Data) {
                            slowestEcho = maxOf(slowestEcho, now - pingAt)
                            pings++
                            awaiting = false
                            pingAt = -1L
                        }
                    }
                    for (client in driven) {
                        if (client.state != State.Handshaking) continue
                        if (api.connIsEstablished(client.conn)) {
                            client.state = State.Established
                            client.establishedAt = now
                        } else if (api.connIsClosed(client.conn)) {
                            client.state = State.Closed
                            client.closedAt = now
                        }
                    }
                    rounds++
                } while ((pending || replies.isNotEmpty()) && rounds < 200)
                if (now < herdAt) next = minOf(next, herdAt)
                for (client in driven) {
                    if (client.state != State.Handshaking) continue
                    val timeout = api.connTimeoutNanos(client.conn)
                    if (timeout >= 0) next = minOf(next, now + timeout)
                }
                now = if (next <= now) now + MILLI else next
                if ((now - START) / MILLI / 500 != lastSample) {
                    lastSample = (now - START) / MILLI / 500
                    println(
                        "[herd timeline] t=${(now - START) / MILLI} ms: client-established=${clients.count {
                            it.state == State.Established
                        }} " +
                            "server-unfinished=${server.parts.handshakesInProgress()} held-by-the-address=${server.parts.holdsFrom(
                                (clients.firstOrNull() ?: probe!!).path,
                            )} " +
                            "accepted=${server.counts.accepted} refused-share=${server.counts.refusedByShare} retries=${server.counts.retriesSent}",
                    )
                }
            }
            val established = clients.count { it.state == State.Established }
            val closed = clients.filter { it.state == State.Closed }
            val initialsPerClient = clients.groupingBy { it.initials.size }.eachCount().toSortedMap()
            val slowest = clients.filter { it.state == State.Established }.maxOfOrNull { (it.establishedAt - START) / MILLI } ?: -1
            val firstClosed = closed.minOfOrNull { (it.closedAt - START) / MILLI } ?: -1
            println(
                "[startup herd] $herdSize clients: established=$established closed=${closed.size} (first at $firstClosed ms), " +
                    "slowest handshake=$slowest ms, server dropped ${server.counts.droppedAdmission} Initials for admission, " +
                    "accepted=${server.counts.accepted}, retries sent=${server.counts.retriesSent}, " +
                    "refused for an address's share=${server.counts.refusedByShare}, " +
                    "stateless replies dropped for a full send batch=${server.counts.repliesDropped}, " +
                    "kernel dropped ${network.kernelDrops} (long-header type-0 datagrams among them: ${network.droppedInitials}), " +
                    "backlog dropped ${server.counts.droppedBacklog}, " +
                    "Initials sent per client (initials=clients)=$initialsPerClient, " +
                    "retransmit times of the last client=${(clients.lastOrNull() ?: probe!!).initials.map { (it - START) / MILLI }} ms",
            )
            assertEquals(
                0,
                closed.size,
                "clients that ended before their handshake completed (idle timeout ${coreTestOptions.idleTimeout}): ${closed.size}",
            )
            assertEquals(herdSize, established, "handshakes completed")
            // The buffer is smaller than the herd, so it may drop what arrives while it is full; by design that is only an Initial, whose client sends again.
            // The server itself loses no reply: a send batch that is full goes out before the next read.
            assertEquals(0L, server.counts.repliesDropped, "stateless replies the server dropped for want of room in its send batch")
            assertEquals(network.kernelDrops, network.droppedInitials, "datagrams the kernel buffer dropped that were not Initials")
            if (probe != null) {
                println("[startup herd] the probe's $pings echoes during the herd took at most ${slowestEcho / MILLI} virtual ms")
                assertEquals(true, pings > 0, "echoes the established probe completed while the herd started")
                assertEquals(0L, slowestEcho, "virtual ns the slowest echo of an established connection took while the herd started")
            }
            afterHandshakes(server, network, clients, now)
        } finally {
            serving?.cancel()
            api.clearThreadVirtualTime()
            if (probe != null) {
                // The probe holds streams the server answered on: it closes and the server hears it, or the server's close waits out
                // its drain for a peer that is silent.
                api.connClose(probe.conn, QuicError.NoError)
                api.setThreadVirtualTimeNanos(network.now)
                while (true) {
                    val length = api.connSend(probe.conn, addressOf(out), MAX_DATAGRAM, sendInfo)
                    if (length <= 0) break
                    network.arrive(Datagram(probe.path, ByteArray(length).also { outView.duplicate().get(it, 0, length) }))
                }
                server.loop.pass(Nanos(network.now))
            }
            clients.forEach { api.connFree(it.conn) }
            // Nothing else runs the loop: asking for the close and then running it to its end is the whole shutdown.
            if (server.loop.life.load() == com.ditchoom.quic.quiche.core.loop.LoopLife.Alive) {
                val closing = async { server.close() }
                yield()
                // The clients are freed and answer nothing: the close ends at its limit, on a clock that runs as a real one does.
                val closeBegan = network.now
                network.startTicking()
                server.loop.run()
                closing.await()
                println(
                    "[startup herd] the close of a server with silent clients took ${(network.now - closeBegan) / MILLI} ms on a running clock",
                )
            }
        }
    }

    private enum class State { Handshaking, Established, Closed }

    private class Client(
        val index: Int,
        val path: PathKey,
        val conn: QuicheConn,
        val recvInfo: com.ditchoom.quic.quiche.QuicheRecvInfo,
    ) {
        var state = State.Handshaking
        var establishedAt = 0L
        var closedAt = 0L
        val initials = ArrayList<Long>()
    }

    private class Datagram(
        val path: PathKey,
        val bytes: ByteArray,
    )

    /**
     * The network between the clients and the server: datagrams cross at once and in order. The server's socket holds
     * [kernelBuffer] datagrams; one that arrives while it is full is lost, as a kernel loses it.
     */
    private class MemoryNetwork(
        private val kernelBuffer: Int,
    ) : DatagramBatchIo {
        var kernelDrops = 0
        var droppedInitials = 0

        fun arrive(datagram: Datagram) {
            if (toServer.size >= kernelBuffer) {
                kernelDrops++
                if (datagram.bytes.isNotEmpty() &&
                    (datagram.bytes[0].toInt() and 0x30) == 0 &&
                    datagram.bytes[0].toInt() < 0
                ) {
                    droppedInitials++
                }
            } else {
                toServer.addLast(datagram)
            }
        }

        override val capability: BatchCapability = BatchCapability.OneByOne
        var now = 0L

        /**
         * While set, the clock runs as real time does from where it stood: a loop that sleeps for a deadline on it sleeps the
         * time that is left, as on a real clock, and finds the deadline reached when it wakes.
         */
        var ticking = false
        private var tickedFrom = 0L
        private var tickedAt = 0L

        fun startTicking() {
            tickedFrom = now
            tickedAt = System.nanoTime()
            ticking = true
        }

        fun reading(): Long {
            if (ticking) now = tickedFrom + (System.nanoTime() - tickedAt)
            return now
        }

        val toServer = ArrayDeque<Datagram>()
        val toClients = ArrayList<Datagram>()

        override fun receive(into: ReceiveBatch): ReceiveBatchResult {
            var got = 0
            while (toServer.isNotEmpty()) {
                val buffer = into.take()
                if (buffer !is ReceiveBuffer) break
                val datagram = toServer.removeFirst()
                val view = (buffer.bytes.owner.unwrapFully() as BaseJvmBuffer).byteBuffer
                (view as Buffer).clear()
                view.put(datagram.bytes)
                into.received(buffer, datagram.bytes.size, datagram.path, ArrivedOn.Unreported)
                got++
            }
            return if (got > 0) ReceiveBatchResult.Got else ReceiveBatchResult.Nothing
        }

        override fun send(batch: SendBatch): SendBatchResult {
            val view: ByteBuffer = (batch.storage.owner.unwrapFully() as BaseJvmBuffer).byteBuffer.duplicate()
            for (n in 0 until batch.pending) {
                val target = batch.targetOf(n) as SendTarget.ServerReply
                (view as Buffer).limit(batch.offsetOf(n) + batch.lengthOf(n)).position(batch.offsetOf(n))
                val bytes = ByteArray(batch.lengthOf(n))
                view.get(bytes)
                toClients.add(Datagram(target.to, bytes))
            }
            return SendBatchResult.AllTaken
        }

        override fun probe(): SocketProbe = SocketProbe.Open

        override fun close(): SocketClosed = SocketClosed
    }

    private fun isInitial(first: Byte): Boolean = first.toInt() and 0xF0 == 0xC0

    private companion object {
        const val CLIENTS = 1_024
        const val PROBE_ECHOES = 20
        val ECHO_DEADLINE = 20.seconds
        const val FIRST_PORT = 20_000
        const val MAX_DATAGRAM = 1_500
        const val START = 1_000_000_000L
        const val MILLI = 1_000_000L
        const val HERD_DELAY = 300 * MILLI
        val OBSERVED = 30.seconds
    }
}
