package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Deadline
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.EarlyDataRule
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicCloseNotice
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.describe
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quicError
import com.ditchoom.quic.quiche.core.demux.loopbackV4
import com.ditchoom.quic.quiche.core.loop.DatagramClass
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.assumeNativeStack
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.describe
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.session.QuicEarlyDataOutcome
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.Measurement)

/**
 * MEASUREMENT, not a gate: one rig for each socket 5.0-alpha03 performance lever, so a fix gets its before and after
 * from the same cells. `MEASURE_LEVER` names one or more levers, comma separated:
 * - `fanout`: a server's downloads to `MEASURE_CLIENTS` clients at once (default 1,8,64): the cost per destination.
 * - `receive`: uploads from 1 and 8 clients: the server's bytes allocated and datagrams per receive call per MiB.
 * - `loops`: uploads and downloads over `MEASURE_CONNECTIONS` (default 64,256) spread over `MEASURE_SERVER_LOOPS`
 *   servers (default 1,2,4). The core serves a port from one loop, so N loops are N servers on N ports for now.
 * - `payload`: one client's upload and download at each `MEASURE_PAYLOADS` maximum UDP payload (default
 *   1200,1350,1452,8950); a size the options refuse is said as its refusal.
 * - `setup`: `MEASURE_HANDSHAKES` (default 256) handshakes a round, full, resumed and resumed with 0-RTT, 1 and 64 at once.
 *
 * `MEASURE_ROLE=local` (default) runs both ends here over 127.0.0.1, or ::1 with `MEASURE_V6=1`; the server binds that
 * address, or the IPv6 wildcard with `MEASURE_WILDCARD=1`. Across machines run
 * `MEASURE_ROLE=server` on one (`MEASURE_PORT`, default 47620, and the ports after it; `MEASURE_SERVER_MINUTES`; the
 * server binds the IPv6 wildcard, or the one address `MEASURE_BIND` names) and
 * `MEASURE_ROLE=client` with `MEASURE_HOST` on the other, both with the same `MEASURE_LEVER`; the client stops the server.
 * Each round runs every cell once, alternating order; the first `MEASURE_WARMUP` (2) of `MEASURE_ROUNDS` (11) are dropped.
 * A cell moves `MEASURE_MIB` (256) MiB in all. Said per cell, median [min-max]: MiB/s; CPU ms per MiB of the server's
 * and client's core threads and of each process; KiB allocated per MiB by the server's core threads and each process;
 * datagrams per send call at the sender and per receive call at the receiver; bytes per datagram. `MEASURE_PROFILE=1`
 * adds `MEASURE_PROFILED_ROUNDS` (3) profiled rounds per cell (the server's whole life when it runs alone) and says the
 * top frames. `MEASURE_DIRECTION` (upload or download) keeps the payload lever to one direction. Reports go to build/measure/.
 */
class LeverMeasurement {
    private val loops = ArrayList<LoopSet>()

    @AfterTest
    fun closeLoops() {
        loops.forEach { it.close() }
        generateSequence { chunks.poll() }.forEach { it.freeIfNeeded() }
    }

    private enum class Lever { Fanout, Receive, Loops, Payload, Setup }

    private enum class Role { Local, Server, Client }

    private enum class Direction { Upload, Download }

    private enum class Handshake { Full, Resumed, EarlyData }

    /** Which rounds a cell's samples are kept from: only the kept ones. */
    private enum class Round { WarmUp, Kept, Profiled }

    /** What a stream asks of the server, by its first byte; any longer stream is an upload. */
    private enum class Ask(
        val tag: Byte,
    ) {
        Download('D'.code.toByte()),
        Stats('C'.code.toByte()),
        Stop('S'.code.toByte()),
    }

    /** One server: its shard among a lever's loops and its maximum UDP payload. */
    private data class ServerSpec(
        val shard: Int,
        val payload: Int,
    )

    /** What the server has spent, as its stats ask answers. */
    private data class ServerUse(
        val process: Spent,
        val loop: Spent,
        val handlers: Spent,
        val calls: CountingShim.Calls,
    ) {
        operator fun minus(other: ServerUse) =
            ServerUse(
                process - other.process,
                loop - other.loop,
                handlers - other.handlers,
                calls - other.calls,
            )

        fun toLongs() =
            longArrayOf(
                process.cpuNanos,
                process.allocatedBytes,
                loop.cpuNanos,
                loop.allocatedBytes,
                handlers.cpuNanos,
                handlers.allocatedBytes,
                calls.sendCalls,
                calls.sent,
                calls.receiveCalls,
                calls.received,
            )

        companion object {
            const val LONGS = 10

            fun of(v: LongArray) =
                ServerUse(Spent(v[0], v[1]), Spent(v[2], v[3]), Spent(v[4], v[5]), CountingShim.Calls(v[6], v[7], v[8], v[9]))
        }
    }

    /** One end of a cell's samples, per kept round. */
    private class Samples {
        val values = LinkedHashMap<String, ArrayList<Double>>()

        fun add(
            name: String,
            value: Double,
        ) {
            if (value.isFinite()) values.getOrPut(name) { ArrayList() } += value
        }

        fun say(
            report: MeasureReport,
            cell: String,
        ) = report.say(
            "[lever] %-44s %s".format(cell, values.entries.joinToString(" | ") { (name, of) -> "$name ${MeasureKit.spread(of)}" }),
        )
    }

    private abstract class Cell(
        val name: String,
    ) {
        val samples = Samples()

        abstract suspend fun connect()

        abstract suspend fun run()
    }

    private val role =
        when (val asked = MeasureKit.env("MEASURE_ROLE") ?: "local") {
            "local" -> Role.Local
            "server" -> Role.Server
            "client" -> Role.Client
            else -> fail("MEASURE_ROLE is local, server or client, not $asked")
        }
    private val levers =
        MeasureKit.env("MEASURE_LEVER")?.split(',')?.map { asked ->
            Lever.entries.firstOrNull { it.name.equals(asked.trim(), ignoreCase = true) }
                ?: fail("MEASURE_LEVER names ${Lever.entries.joinToString { it.name.lowercase() }}, not $asked")
        } ?: emptyList()
    private val v6 = MeasureKit.env("MEASURE_V6") == "1"

    /** `MEASURE_WILDCARD=1`: a [Role.Local] server binds the IPv6 wildcard (dual stack), as a [Role.Server] does. */
    private val wildcard = MeasureKit.env("MEASURE_WILDCARD") == "1"
    private val basePort = MeasureKit.int("MEASURE_PORT", DEFAULT_PORT)

    /** The address a [Role.Server] binds: `MEASURE_BIND`, else the IPv6 wildcard (dual stack). */
    private fun serverBind(port: Int): PeerKey =
        when (val named = MeasureKit.env("MEASURE_BIND")) {
            null -> PeerKey.v6(port, 0L, 0L)
            else -> {
                val bytes = InetAddress.getByName(named).address
                when (bytes.size) {
                    4 -> PeerKey.v4(port, ByteBuffer.wrap(bytes).int.toLong() and 0xffffffffL)
                    else -> ByteBuffer.wrap(bytes).let { PeerKey.v6(port, it.long, it.long) }
                }
            }
        }

    private val mib = MeasureKit.int("MEASURE_MIB", 256)

    /** `MEASURE_DIRECTION=upload` or `download`: the payload lever runs that direction only (a profile of one). */
    private val directions =
        when (val asked = MeasureKit.env("MEASURE_DIRECTION")) {
            null -> Direction.entries
            else ->
                listOf(
                    Direction.entries.firstOrNull { it.name.equals(asked, ignoreCase = true) }
                        ?: fail("MEASURE_DIRECTION is upload or download, not $asked"),
                )
        }
    private val payloads = MeasureKit.ints("MEASURE_PAYLOADS", listOf(1200, 1350, 1452, 8950))
    private val serverLoops = MeasureKit.ints("MEASURE_SERVER_LOOPS", listOf(1, 2, 4))

    /** Read once a lever is asked on a native stack: the rig counts the shim's calls, and the JDK stack has none. */
    private val real by lazy { testNetStack as NetStack.Native }
    private val serverShim by lazy { CountingShim(real.shim) }
    private val clientShim by lazy { CountingShim(real.shim) }
    private val serverLoop = ThreadGroupMeter(ThreadGroupName.ServerLoop)
    private val serverHandlers = ThreadGroupMeter(ThreadGroupName.ServerHandlers)
    private val clientThreads = ThreadGroupMeter(ThreadGroupName.ClientLoops)

    /** Every server the asked levers use, in one order both ends agree on: a server's port is the base plus its index. */
    private val specs: List<ServerSpec> =
        levers
            .flatMap { lever ->
                when (lever) {
                    Lever.Loops -> (0 until serverLoops.max()).map { ServerSpec(it, DEFAULT_PAYLOAD) }
                    Lever.Payload -> payloads.map { ServerSpec(0, it) }
                    Lever.Fanout, Lever.Receive, Lever.Setup -> listOf(ServerSpec(0, DEFAULT_PAYLOAD))
                }
            }.distinct()
            .sortedWith(compareBy({ it.shard }, { it.payload }))

    private fun optionsOf(payload: Int) = options.withMaxUdpPayloadSize(payload.bytes)

    @Test
    fun levers() {
        if (levers.isEmpty()) return
        assumeNativeStack()
        val report =
            MeasureReport("lever-${levers.joinToString("-") { it.name.lowercase() }}-${role.name.lowercase()}${if (v6) "-v6" else ""}")
        report.say("[lever] ${role.name.lowercase()} on ${MeasureKit.platform()}; ${real.shim.binding}; levers ${levers.joinToString()}")
        recordedBlocking(Dispatchers.IO) {
            when (role) {
                Role.Local -> withServers(report) { ports -> measure(report, ports, if (v6) "::1" else "127.0.0.1") }
                Role.Server ->
                    withServers(report) {
                        report.say("[lever] READY on ${specs.size} ports from $basePort")
                        val life = MeasureKit.int("MEASURE_SERVER_MINUTES", 30).minutes
                        when (MeasureKit.env("MEASURE_PROFILE")) {
                            "1" ->
                                profiled("server", report, listOf(ThreadGroupName.ServerLoop, ThreadGroupName.ServerHandlers)) {
                                    withTimeoutOrNull(life) { stopped.await() }
                                }
                            else -> withTimeoutOrNull(life) { stopped.await() }
                        }
                    }
                Role.Client -> {
                    val host = MeasureKit.env("MEASURE_HOST") ?: fail("MEASURE_HOST is the server's address")
                    val served = specs.withIndex().filter { (_, spec) -> honoured(spec, report) }
                    measure(report, served.associate { (index, spec) -> spec to basePort + index }, host)
                }
            }
        }
        report.write()
    }

    private val stopped = CompletableDeferred<Unit>()

    /** Whether the options of [spec] are honoured; a refusal is said, as that spec's baseline. */
    private fun honoured(
        spec: ServerSpec,
        report: MeasureReport,
    ): Boolean =
        when (val verdict = verdictOn(optionsOf(spec.payload))) {
            is OptionVerdict.Refused -> {
                report.say("[lever] max UDP payload ${spec.payload} REFUSED: ${verdict.refusal}")
                false
            }
            OptionVerdict.Honoured -> true
        }

    /** Serves every spec the options honour, each on its own loop, then runs [body] with their ports. */
    private suspend fun withServers(
        report: MeasureReport,
        body: suspend (Map<ServerSpec, Int>) -> Unit,
    ) {
        val stack = NetStack.Native(serverShim, real.waits)
        val ports = HashMap<ServerSpec, Int>()

        suspend fun from(index: Int) {
            if (index == specs.size) return body(ports)
            val spec = specs[index]
            val options = optionsOf(spec.payload)
            if (!honoured(spec, report)) return from(index + 1)
            val bind =
                when (role) {
                    Role.Server -> serverBind(basePort + index)
                    Role.Local, Role.Client ->
                        when {
                            wildcard -> PeerKey.v6(0, 0L, 0L)
                            v6 -> PeerKey.v6(0, 0L, 1L)
                            else -> loopbackV4()
                        }
                }
            withCoreServer(
                realClock,
                bind = bind,
                options = options.forServer().withEarlyDataRule(EarlyDataRule.Accepted),
                stack = stack,
                onConnection = { core -> core.public().run { acceptEachStream { answer(this) }.let { reportEnd(awaitQuicEnd()) } } },
            ) { server ->
                ports[spec] = server.port
                from(index + 1)
            }
        }
        from(0)
    }

    /** Says a server connection's end unless it closed cleanly, with what it threw: the client sees only the code. */
    private fun reportEnd(end: QuicConnectionEnd) {
        val clean =
            when (end) {
                is QuicConnectionEnd.Closed.ByUs.App, is QuicConnectionEnd.Closed.ByPeer -> end.quicError is QuicError.NoError
                QuicConnectionEnd.Closed.ByUs.ServerStopped(QuicCloseNotice.Sent) -> true
                else -> false
            }
        if (clean) return
        println("[lever] server connection ended: ${end.describe()} ($end)")
        when (end) {
            is QuicConnectionEnd.Crashed -> end.cause.printStackTrace(System.out)
            else -> Unit
        }
    }

    private suspend fun answer(incoming: QuicIncomingStream) {
        val (send, receive) = incoming as QuicStream
        val head = ByteArray(HEAD)
        var bytes = 0L
        drain(receive) { chunk ->
            while (chunk.remaining() > 0 && bytes < HEAD) head[(bytes++).toInt()] = chunk.readByte()
            bytes += chunk.remaining()
            chunk.position(chunk.limit())
        }
        if (bytes >= HEAD) {
            reply(send, longArrayOf(bytes))
        } else {
            when (head[0]) {
                Ask.Download.tag -> push(send, long(head, 1))
                // Counted off the handler threads, which are measured: listing threads allocates.
                Ask.Stats.tag ->
                    reply(
                        send,
                        withContext(Dispatchers.Default) {
                            ServerUse(Spent.now(), serverLoop.use(), serverHandlers.use(), serverShim.snapshot()).toLongs()
                        },
                    )
                Ask.Stop.tag -> stopped.complete(Unit)
                else -> fail("unknown ask ${head[0]} of $bytes B")
            }
        }
        send.closeWrite()
    }

    private suspend fun measure(
        report: MeasureReport,
        ports: Map<ServerSpec, Int>,
        host: String,
    ) {
        val rounds = MeasureKit.int("MEASURE_ROUNDS", 11)
        val warmUp = MeasureKit.int("MEASURE_WARMUP", 2)
        val clientLoops =
            LoopSet(
                MeasureKit.int("MEASURE_CLIENT_LOOPS", 4),
                clock = realClock,
                stack = NetStack.Native(clientShim, real.waits),
                // Jumbo, as the process's shared loops for a loopback or jumbo route; `MEASURE_CLIENT_DATAGRAMS=standard`
                // is a client on a 1500-byte route, which advertises and probes no further than its options.
                datagrams = if (MeasureKit.env("MEASURE_CLIENT_DATAGRAMS") == "standard") DatagramClass.Standard else DatagramClass.Jumbo,
            ).also(loops::add)
        val connections = HashMap<Pair<ServerSpec, Int>, QuicConnection>()

        suspend fun connection(
            spec: ServerSpec,
            index: Int,
        ): QuicConnection =
            connections.getOrPut(spec to index) {
                connectCore(
                    realClock,
                    ports[spec] ?: fail("no server for $spec"),
                    host = host,
                    loops = clientLoops,
                    options = optionsOf(spec.payload),
                    timeout = 30.seconds,
                ).connection.public()
            }
        val control = connection(specs.first(), CONTROL)

        suspend fun serverUse(): ServerUse = ServerUse.of(ask(control, Ask.Stats, 0, ServerUse.LONGS))

        /** Bulk over [count] connections spread round-robin over [shards] servers of [payload]: [mib] MiB in all. */
        fun bulk(
            name: String,
            direction: Direction,
            count: Int,
            shards: Int = 1,
            payload: Int = DEFAULT_PAYLOAD,
        ): Cell? {
            val shardSpecs = (0 until shards).map { ServerSpec(it, payload) }
            if (shardSpecs.any { it !in ports }) {
                report.say("[lever] $name: not run, its server was refused or not asked for")
                return null
            }
            val each = mib.toLong() * MIB / count
            return object : Cell(name) {
                lateinit var mine: List<QuicConnection>

                override suspend fun connect() {
                    mine = (0 until count).map { connection(shardSpecs[it % shards], it / shards) }
                }

                override suspend fun run() {
                    val server0 = serverUse()
                    val client0 = clientShim.snapshot()
                    val process0 = Spent.now()
                    val clientCpu0 = clientThreads.cpuNanos()
                    val t0 = System.nanoTime()
                    coroutineScope {
                        for (connection in mine) {
                            launch {
                                when (direction) {
                                    Direction.Upload -> upload(connection, each)
                                    Direction.Download -> download(connection, each)
                                }
                            }
                        }
                    }
                    val seconds = (System.nanoTime() - t0) / 1e9
                    val server = serverUse() - server0
                    val client = clientShim.snapshot() - client0
                    val process = Spent.now() - process0
                    val moved = each * count / MIB.toDouble()
                    val (sender, receiver) = if (direction == Direction.Upload) client to server.calls else server.calls to client
                    if (round != Round.Kept) return
                    samples.add("MiB/s", moved / seconds)
                    samples.add("srv loop ms/MiB", server.loop.cpuNanos / 1e6 / moved)
                    samples.add("srv hnd ms/MiB", server.handlers.cpuNanos / 1e6 / moved)
                    samples.add("cli loop ms/MiB", (clientThreads.cpuNanos() - clientCpu0) / 1e6 / moved)
                    if (role == Role.Client) samples.add("srv proc ms/MiB", server.process.cpuNanos / 1e6 / moved)
                    samples.add(if (role == Role.Local) "proc ms/MiB" else "cli proc ms/MiB", process.cpuNanos / 1e6 / moved)
                    samples.add("srv loop KiB/MiB", server.loop.allocatedBytes / 1024.0 / moved)
                    samples.add("srv hnd KiB/MiB", server.handlers.allocatedBytes / 1024.0 / moved)
                    if (role == Role.Client) samples.add("srv proc KiB/MiB", server.process.allocatedBytes / 1024.0 / moved)
                    samples.add(if (role == Role.Local) "proc KiB/MiB" else "cli proc KiB/MiB", process.allocatedBytes / 1024.0 / moved)
                    samples.add("dgrams/send", sender.sent.toDouble() / sender.sendCalls)
                    samples.add("dgrams/recv", receiver.received.toDouble() / receiver.receiveCalls)
                    samples.add("B/dgram", moved * MIB / sender.sent)
                }
            }
        }

        val cells = ArrayList<Cell>()
        for (lever in levers) {
            when (lever) {
                Lever.Fanout ->
                    MeasureKit.ints("MEASURE_CLIENTS", listOf(1, 8, 64)).forEach { n ->
                        cells += listOfNotNull(bulk("fanout download, $n clients", Direction.Download, n))
                    }
                Lever.Receive ->
                    listOf(1, 8).forEach { n -> cells += listOfNotNull(bulk("receive upload, $n clients", Direction.Upload, n)) }
                Lever.Loops ->
                    for (k in serverLoops) {
                        for (c in MeasureKit.ints("MEASURE_CONNECTIONS", listOf(64, 256))) {
                            for (direction in Direction.entries) {
                                cells += listOfNotNull(bulk("loops $k, $c conns, ${direction.name.lowercase()}", direction, c, shards = k))
                            }
                        }
                    }
                Lever.Payload ->
                    for (payload in payloads) {
                        for (direction in directions) {
                            cells += listOfNotNull(bulk("payload $payload, ${direction.name.lowercase()}", direction, 1, payload = payload))
                        }
                    }
                Lever.Setup ->
                    for (mode in Handshake.entries) {
                        for (at in listOf(1, 64)) {
                            cells += setup(mode, at, ports.getValue(ServerSpec(0, DEFAULT_PAYLOAD)), host, clientLoops, ::serverUse)
                        }
                    }
            }
        }
        cells.forEach { it.connect() }
        report.say("[lever] ${cells.size} cells to $host; $mib MiB a bulk cell, $rounds rounds, first $warmUp dropped")
        for (n in 0 until rounds) {
            round = if (n >= warmUp) Round.Kept else Round.WarmUp
            for (cell in if (n % 2 == 0) cells else cells.asReversed()) cell.run()
            println("[lever] round $n done")
        }
        round = Round.Profiled
        for (cell in cells) cell.samples.say(report, cell.name)
        for (cell in cells) {
            profiled(cell.name, report, ThreadGroupName.entries) {
                repeat(MeasureKit.int("MEASURE_PROFILED_ROUNDS", 3)) { cell.run() }
            }
        }
        if (role == Role.Client && MeasureKit.env("MEASURE_KEEP_SERVER") != "1") ask(control, Ask.Stop, 0, 0)
        coroutineScope { connections.values.forEach { launch { it.close() } } }
    }

    @Volatile
    private var round = Round.WarmUp

    /** [HANDSHAKES] handshakes a round, [at] at once, each connected, given its ticket and closed. */
    private fun setup(
        mode: Handshake,
        at: Int,
        port: Int,
        host: String,
        clientLoops: LoopSet,
        serverUse: suspend () -> ServerUse,
    ): Cell =
        object : Cell("setup ${mode.name.lowercase()}, $at at once") {
            val handshakes = MeasureKit.int("MEASURE_HANDSHAKES", HANDSHAKES)
            val tickets = Channel<QuicSessionTicket>(Channel.UNLIMITED)
            val resumed = AtomicLong()
            val earlyAccepted = AtomicLong()
            val ticketless = AtomicLong()

            /** Wall time spent in each step of a handshake, summed over the round. */
            val phases =
                object {
                    val connect = AtomicLong()
                    val ticket = AtomicLong()
                    val close = AtomicLong()
                }

            suspend fun once() {
                val resumption =
                    when (mode) {
                        Handshake.Full -> QuicResumption.None
                        Handshake.Resumed -> tickets.tryReceive().getOrNull()?.let { QuicResumption.Resume(it) } ?: QuicResumption.None
                        Handshake.EarlyData ->
                            tickets.tryReceive().getOrNull()?.let { QuicResumption.ResumeWithEarlyData(it) {} } ?: QuicResumption.None
                    }
                val t0 = System.nanoTime()
                val client =
                    connectCore(
                        realClock,
                        port,
                        host = host,
                        loops = clientLoops,
                        options = options.withResumption(resumption),
                        timeout = 30.seconds,
                    )
                val connection = client.connection
                val t1 = System.nanoTime()
                when (val outcome = connection.resumption) {
                    is QuicResumptionOutcome.Resumed -> {
                        resumed.incrementAndGet()
                        when (outcome.earlyData) {
                            QuicEarlyDataOutcome.Accepted -> earlyAccepted.incrementAndGet()
                            is QuicEarlyDataOutcome.NotAccepted -> Unit
                        }
                    }
                    is QuicResumptionOutcome.FullHandshake -> Unit
                }
                when (
                    val ticket =
                        withTimeoutOrNull(
                            TICKET_WAIT,
                        ) { connection.sessionTicket.first { it is QuicSessionTicketState.Issued } }
                ) {
                    is QuicSessionTicketState.Issued -> if (mode != Handshake.Full) tickets.trySend(ticket.ticket)
                    QuicSessionTicketState.NotIssued, null -> ticketless.incrementAndGet()
                }
                val t2 = System.nanoTime()
                connection.public().close()
                phases.connect.addAndGet(t1 - t0)
                phases.ticket.addAndGet(t2 - t1)
                phases.close.addAndGet(System.nanoTime() - t2)
            }

            suspend fun many(count: Int) =
                coroutineScope {
                    val left = AtomicInteger(count)
                    repeat(at) { launch { while (left.getAndDecrement() > 0) once() } }
                }

            override suspend fun connect() {
                if (mode != Handshake.Full) many(at)
            }

            override suspend fun run() {
                resumed.set(0)
                earlyAccepted.set(0)
                ticketless.set(0)
                phases.connect.set(0)
                phases.ticket.set(0)
                phases.close.set(0)
                val server0 = serverUse()
                val process0 = Spent.now()
                val clientCpu0 = clientThreads.cpuNanos()
                val t0 = System.nanoTime()
                many(handshakes)
                val seconds = (System.nanoTime() - t0) / 1e9
                val server = serverUse() - server0
                val process = Spent.now() - process0
                if (round != Round.Kept) return
                samples.add("handshakes/s", handshakes / seconds)
                samples.add("srv loop us/hs", server.loop.cpuNanos / 1e3 / handshakes)
                samples.add("srv hnd us/hs", server.handlers.cpuNanos / 1e3 / handshakes)
                samples.add("cli loop us/hs", (clientThreads.cpuNanos() - clientCpu0) / 1e3 / handshakes)
                if (role == Role.Client) samples.add("srv proc us/hs", server.process.cpuNanos / 1e3 / handshakes)
                samples.add(if (role == Role.Local) "proc us/hs" else "cli proc us/hs", process.cpuNanos / 1e3 / handshakes)
                samples.add("srv loop KiB/hs", server.loop.allocatedBytes / 1024.0 / handshakes)
                samples.add("srv hnd KiB/hs", server.handlers.allocatedBytes / 1024.0 / handshakes)
                samples.add(if (role == Role.Local) "proc KiB/hs" else "cli proc KiB/hs", process.allocatedBytes / 1024.0 / handshakes)
                samples.add("resumed %", 100.0 * resumed.get() / handshakes)
                samples.add("0-RTT accepted %", 100.0 * earlyAccepted.get() / handshakes)
                samples.add("no ticket %", 100.0 * ticketless.get() / handshakes)
                samples.add("connect ms", phases.connect.get() / 1e6 / handshakes)
                samples.add("ticket ms", phases.ticket.get() / 1e6 / handshakes)
                samples.add("close ms", phases.close.get() / 1e6 / handshakes)
            }
        }

    private suspend fun upload(
        connection: QuicConnection,
        bytes: Long,
    ) {
        val (send, receive) = connection.open().getOrElse { fail("no stream: $it") }
        push(send, bytes)
        send.closeWrite()
        val got = read(receive, 1)[0]
        if (got != bytes) fail("server read $got B of $bytes; connection ${connection.life()}")
    }

    private suspend fun download(
        connection: QuicConnection,
        bytes: Long,
    ) {
        var got = 0L
        val (send, receive) = connection.open().getOrElse { fail("no stream: $it") }
        request(connection, send, Ask.Download, bytes)
        drain(receive) { chunk ->
            got += chunk.remaining()
            chunk.position(chunk.limit())
        }
        if (got != bytes) fail("downloaded $got B of $bytes; connection ${connection.life()}")
    }

    /** Asks [what] with [argument] and reads [answers] longs back. */
    private suspend fun ask(
        connection: QuicConnection,
        what: Ask,
        argument: Long,
        answers: Int,
    ): LongArray {
        val (send, receive) = connection.open().getOrElse { fail("no stream: $it") }
        request(connection, send, what, argument)
        return read(receive, answers)
    }

    private suspend fun request(
        connection: QuicConnection,
        send: QuicSendStream,
        what: Ask,
        argument: Long,
    ) {
        val request = connection.bufferFactory.allocate(9.bytes)
        try {
            request.writeByte(what.tag)
            request.writeLong(argument)
            request.resetForRead()
            send.seam.write(request, policy = Deadline.Within(IO_TIMEOUT))
        } finally {
            request.freeIfNeeded()
        }
        send.closeWrite()
    }

    private suspend fun read(
        receive: QuicReceiveStream,
        count: Int,
    ): LongArray {
        val bytes = ByteArray(count * Long.SIZE_BYTES)
        var at = 0
        drain(receive) { chunk -> while (chunk.remaining() > 0) bytes[at++] = chunk.readByte() }
        return LongArray(count) { long(bytes, it * Long.SIZE_BYTES) }
    }

    private suspend fun reply(
        send: QuicSendStream,
        values: LongArray,
    ) {
        val buffer =
            BufferPool.io.allocate((values.size * Long.SIZE_BYTES).bytes)
        try {
            values.forEach { buffer.writeLong(it) }
            buffer.resetForRead()
            send.seam.write(buffer, policy = Deadline.Within(IO_TIMEOUT))
        } finally {
            buffer.freeIfNeeded()
        }
    }

    /** Writes [bytes] from one filled chunk rewound each time: the transport is measured, not the filling. */
    private suspend fun push(
        send: QuicSendStream,
        bytes: Long,
    ) {
        val chunk = chunks.poll() ?: filledChunk()
        try {
            var left = bytes
            while (left > 0) {
                val n = minOf(left, CHUNK.toLong()).toInt()
                chunk.position(0)
                chunk.setLimit(n)
                send.seam.write(chunk, policy = Deadline.Within(IO_TIMEOUT))
                left -= n
            }
        } finally {
            chunks.add(chunk)
        }
    }

    /** Filled chunks a push takes and gives back: after the first round no push allocates or fills one. */
    private val chunks = ConcurrentLinkedQueue<PlatformBuffer>()

    private fun filledChunk(): PlatformBuffer {
        val chunk = BufferPool.io.allocate(CHUNK.bytes)
        repeat(CHUNK / Long.SIZE_BYTES) { chunk.writeLong(it * 0x0101_0101_0101_0101L) }
        return chunk
    }

    private suspend fun drain(
        receive: QuicReceiveStream,
        onChunk: (ReadBuffer) -> Unit,
    ) {
        val policy = Deadline.Within(IO_TIMEOUT)
        while (receive.seam.read(policy) { onChunk(it) }.fold({ true }, { false })) {
            // Each chunk is released when the block returns.
        }
    }

    private companion object {
        const val MIB = 1024 * 1024
        const val CHUNK = 64 * 1024
        const val DEFAULT_PORT = 47620
        const val DEFAULT_PAYLOAD = 1350
        const val HANDSHAKES = 256

        /** The index of the connection that asks for the server's stats. */
        const val CONTROL = -1

        /** A request is shorter than this; an upload is longer. */
        const val HEAD = 16
        val IO_TIMEOUT = 60.seconds
        val TICKET_WAIT = 2.seconds

        val options =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("bench")))
                .withCertificateCheck(QuicCertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(10.minutes) as IdleTimeout.After.Made.Ok).timeout)
                .withFlowControl(
                    FlowControl.Default
                        .withInitialMaxData((64L * MIB).bytes)
                        .withInitialMaxStreamDataBidiLocal((16L * MIB).bytes)
                        .withInitialMaxStreamDataBidiRemote((16L * MIB).bytes),
                ).withIncomingStreams(IncomingStreams.Accept(bidirectional = QuicStreamLimit(1_000_000u)))

        fun long(
            of: ByteArray,
            from: Int,
        ): Long = (from until from + Long.SIZE_BYTES).fold(0L) { value, i -> (value shl 8) or (of[i].toLong() and 0xFF) }
    }
}
