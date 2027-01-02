package com.ditchoom.quic.quiche

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeBytes
import com.ditchoom.buffer.writeText
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QUIC_ISSUED_CONN_ID_LEN
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.encodeAlpnList
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.conn.PtoRule
import com.ditchoom.udp.UdpSocket
import com.ditchoom.udp.encodeToNative
import kotlin.random.Random
import kotlin.time.Duration

/** What a [QuichePairByHand] starts from besides its options: how each end times its handshake, and whether it resumes a session. */
internal class PairOpening(
    val pto: PtoRule,
    val serverPto: PtoRule,
    val session: PairSession,
    /** The name the client asks for: its length is in the first flight, whose bytes open the congestion window. */
    val serverName: String = "localhost",
    val resetToken: ResetToken = ResetToken.None,
) {
    companion object {
        val Plain = PairOpening(PtoRule.Rfc9002, PtoRule.Rfc9002, PairSession.Fresh)
    }
}

/**
 * Whether the server offers a stateless reset token in its handshake, as a core server does. Its 18 bytes count towards what the
 * server's path sent, and so towards the moment of its first MTU probe.
 */
internal enum class ResetToken { None, Offered }

/**
 * What session the client offers: none ([Fresh]), one both ends hold, so that no certificate is sent ([Resumed], RFC 8446 §2.2), or one of a server
 * whose ticket keys are gone ([Declined]): a whole handshake whose first datagram holds the ticket, under the padding all first datagrams have.
 */
internal enum class PairSession { Fresh, Resumed, Declined }

/**
 * A real client/server quiche pair with no driver and no pipe: every datagram either side writes is
 * returned to the test, which decides whether the other side receives it. For a scenario whose outcome
 * depends on the order of sends, losses and stream writes inside one quiche connection — an order the
 * sim's drivers settle by thread timing — this states the order instead.
 *
 * The client has [CLIENT_ENDPOINTS] local endpoints, numbered from 0 (the one it connects from), so a
 * scenario can probe and migrate between paths; each [Datagram] names the endpoint it crosses.
 *
 * Both connections read one virtual clock that moves only in [elapse], which also fires every quiche
 * timer falling due on the way; [bringTimerForward] sets one connection's clock ahead of it. Loss is
 * staged by not delivering a datagram; quiche declares it lost by packet threshold (RFC 9002 §6.1.1)
 * once three later packets are acknowledged, or by its timers.
 */
internal class QuichePairByHand private constructor(
    env: MigrationSimEnv,
    clientEndpoints: List<SocketAddress>,
    serverSocket: SocketAddress,
    options: QuicClientOptions,
    serverOptions: QuicServerOptions,
    configureClient: (QuicheConfig) -> Unit,
    configureServerToo: (QuicheConfig) -> Unit,
    ceilings: Map<QuicRole, ReceiveCeiling>,
    private val opening: PairOpening,
) {
    /** A connection's next quiche timer. */
    sealed interface Timer {
        data object Unarmed : Timer

        data class DueIn(
            val span: Duration,
        ) : Timer
    }

    /** How a connection stands. */
    enum class Ending { Open, IdleTimeout, ClosedLocally, ClosedByPeer }

    /** A datagram as the network carries it: its bytes, and the client endpoint it leaves or reaches. */
    class Datagram(
        val bytes: ByteArray,
        val clientEndpoint: Int,
    ) {
        /**
         * The packet types coalesced in this datagram, in order, read from the unprotected long headers
         * (RFC 9000 §17.2): `Initial`, `0-RTT`, `Handshake`, `Retry`, then `1-RTT` for a short header,
         * which always ends a datagram. Zero bytes after the last packet are padding, not a packet.
         */
        val packetTypes: List<String>
            get() = packets.map { it.first }

        /** The bytes of the first coalesced packet of [type] (one of [packetTypes]), header included. */
        fun packet(type: String): ByteArray = packets.first { it.first == type }.second.let { bytes.copyOfRange(it.first, it.last + 1) }

        /** Each coalesced packet's type and the bytes it spans, as [packetTypes] reads them. */
        private val packets: List<Pair<String, IntRange>>
            get() =
                buildList {
                    var at = 0
                    while (at < bytes.size) {
                        val start = at
                        val first = bytes[at].toInt() and 0xFF
                        if (first and 0x80 == 0) {
                            // A short header has the fixed bit set; zeros are padding after the last packet.
                            if (first and 0x40 != 0) add("1-RTT" to (start until bytes.size))
                            return@buildList
                        }
                        val type = (first shr 4) and 0x03
                        if (type == RETRY) {
                            add(LONG_HEADER_TYPES[type] to (start until bytes.size))
                            return@buildList
                        }
                        at += 5 // flags, version
                        at += 1 + (bytes[at].toInt() and 0xFF) // DCID
                        at += 1 + (bytes[at].toInt() and 0xFF) // SCID
                        if (type == INITIAL) {
                            val (tokenLength, width) = varint(at)
                            at += width + tokenLength.toInt()
                        }
                        val (length, width) = varint(at)
                        at += width + length.toInt()
                        add(LONG_HEADER_TYPES[type] to (start until at))
                    }
                }

        private fun varint(at: Int): Pair<Long, Int> {
            val first = bytes[at].toInt() and 0xFF
            val width = 1 shl (first shr 6)
            var value = (first and 0x3F).toLong()
            for (i in 1 until width) value = (value shl 8) or (bytes[at + i].toLong() and 0xFF)
            return value to width
        }

        private companion object {
            val LONG_HEADER_TYPES = listOf("Initial", "0-RTT", "Handshake", "Retry")
            const val INITIAL = 0
            const val RETRY = 3
        }
    }

    private val api = env.api
    private val skips = env.skips
    private val bufferFactory = leakedMemory()
    private val clientAddrs = clientEndpoints.map { env.codec.encodeToNative(it, bufferFactory) }
    private val serverAddr = env.codec.encodeToNative(serverSocket, bufferFactory)
    private val clientCfg = api.configNew(QUICHE_V1)
    private val serverCfg = api.configNew(QUICHE_V1)
    private val datagram = bufferFactory.allocate(MAX_DATAGRAM.bytes)
    private val clientRecvInfos =
        clientAddrs.map { api.recvInfoNew(serverAddr.address, serverAddr.length, it.address, it.length) }
    private val serverRecvInfos =
        clientAddrs.map { api.recvInfoNew(it.address, it.length, serverAddr.address, serverAddr.length) }
    private val sendInfo = api.sendInfoNew()
    private val seqOut = bufferFactory.allocate(8.bytes)
    private val eventLocal = bufferFactory.allocate(SOCKADDR_STORAGE_SIZE.bytes)
    private val eventLocalLen = bufferFactory.allocate(4.bytes)
    private val eventPeer = bufferFactory.allocate(SOCKADDR_STORAGE_SIZE.bytes)
    private val eventPeerLen = bufferFactory.allocate(4.bytes)
    private val cidRandom = Random(CID_SEED)
    private var now: Duration = Duration.ZERO
    val client: QuicheConn
    val server: QuicheConn

    init {
        applyOptions(clientCfg, QuicRole.Client, options, ceilings)
        configureClient(clientCfg)
        configureServer(serverCfg, env, serverOptions, ceilings)
        configureServerToo(serverCfg)
        when (val pto = opening.pto) {
            is PtoRule.Rfc9002 -> Unit
            is PtoRule.Adaptive -> api.configSetInitialRtt(clientCfg, pto.priorNanos)
        }
        val offered =
            when (opening.session) {
                PairSession.Fresh -> TicketBytes.None
                PairSession.Resumed -> earnTicket(serverCfg)
                PairSession.Declined -> {
                    // BoringSSL draws each config's ticket keys: a ticket of this one is none to the server's.
                    val gone = api.configNew(QUICHE_V1)
                    configureServer(gone, env, serverOptions, ceilings)
                    earnTicket(gone).also { api.configFree(gone) }
                }
            }
        client = newClient(Random(CLIENT_SEED))
        when (offered) {
            TicketBytes.None -> Unit
            is TicketBytes.Held -> {
                val rc =
                    at {
                        api.connSetSession(
                            client,
                            offered.bytes.nativeMemoryAccess!!
                                .nativeAddress
                                .toLong(),
                            offered.length,
                        )
                    }
                check(rc == 0) { "quiche_conn_set_session answered $rc" }
                offered.bytes.freeNativeMemory()
            }
        }
        server = newServer(Random(SERVER_SEED))
        capped(client, opening.pto)
        capped(server, opening.serverPto)
    }

    private fun applyOptions(
        cfg: QuicheConfig,
        role: QuicRole,
        options: QuicOptions,
        ceilings: Map<QuicRole, ReceiveCeiling>,
    ) {
        val alpn = encodeAlpnList(options.applicationProtocols, bufferFactory)
        api.configSetApplicationProtos(cfg, alpn.nativeMemoryAccess!!.nativeAddress.toLong(), alpn.remaining())
        alpn.freeNativeMemory()
        applyQuicOptions(options, SimQuicConfigCalls(api, cfg), ceilings[role] ?: ReceiveCeiling.OfOptions)
    }

    private fun configureServer(
        cfg: QuicheConfig,
        env: MigrationSimEnv,
        options: QuicServerOptions,
        ceilings: Map<QuicRole, ReceiveCeiling>,
    ) {
        applyOptions(cfg, QuicRole.Server, options, ceilings)
        simNullTerminated(env.certChainPath, bufferFactory).let { buf ->
            check(api.configLoadCertChainFromPemFile(cfg, buf.nativeMemoryAccess!!.nativeAddress.toLong()) == 0)
            buf.freeNativeMemory()
        }
        simNullTerminated(env.privKeyPath, bufferFactory).let { buf ->
            check(api.configLoadPrivKeyFromPemFile(cfg, buf.nativeMemoryAccess!!.nativeAddress.toLong()) == 0)
            buf.freeNativeMemory()
        }
        when (opening.resetToken) {
            ResetToken.None -> Unit
            ResetToken.Offered -> {
                val token = bufferFactory.allocate(RESET_TOKEN_BYTES.bytes)
                repeat(RESET_TOKEN_BYTES) { token.writeByte(it.toByte()) }
                api.configSetStatelessResetToken(cfg, token.nativeMemoryAccess!!.nativeAddress.toLong())
                token.freeNativeMemory()
            }
        }
        when (val pto = opening.serverPto) {
            is PtoRule.Rfc9002 -> Unit
            is PtoRule.Adaptive -> api.configSetInitialRtt(cfg, pto.priorNanos)
        }
    }

    private sealed interface TicketBytes {
        data object None : TicketBytes

        class Held(
            val bytes: PlatformBuffer,
            val length: Int,
        ) : TicketBytes
    }

    /** The core's handshake ceiling on [conn], as its `Handshake` sets it. */
    private fun capped(
        conn: QuicheConn,
        rule: PtoRule,
    ) = when (rule) {
        is PtoRule.Rfc9002 -> Unit
        is PtoRule.Adaptive ->
            at { api.connSetHandshakePtoCeiling(conn, PtoCeiling.Growing(rule.firstCeilingNanos, CEILING_GROWTH, CEILING_MAX_NANOS)) }
    }

    /** A whole connection between the client's config and [issuer], for the ticket its server gives. */
    private fun earnTicket(issuer: QuicheConfig): TicketBytes {
        val first = newClient(Random(CLIENT_SEED + 1))
        val other = newServer(Random(SERVER_SEED + 1), issuer)

        fun carry(
            from: QuicheConn,
            to: QuicheConn,
            info: QuicheRecvInfo,
        ): Boolean {
            var any = false
            while (true) {
                val n = at { api.connSend(from, datagram.nativeMemoryAccess!!.nativeAddress.toLong(), MAX_DATAGRAM, sendInfo) }
                if (n <= 0) return any
                any = true
                at { api.connRecv(to, datagram.nativeMemoryAccess!!.nativeAddress.toLong(), n, info) }
            }
        }
        while (carry(first, other, serverRecvInfos.first()) or carry(other, first, clientRecvInfos.first())) Unit
        val length = at { api.connSession(first, 0L, 0) }
        check(length > 0) { "the server gave no ticket" }
        val bytes = bufferFactory.allocate(length.bytes)
        at { api.connSession(first, bytes.nativeMemoryAccess!!.nativeAddress.toLong(), length) }
        api.connFree(first)
        api.connFree(other)
        return TicketBytes.Held(bytes, length)
    }

    private fun newClient(random: Random): QuicheConn {
        val serverName = simNullTerminated(opening.serverName, bufferFactory)
        val scid = testScid(bufferFactory, random)
        val primary = clientAddrs.first()
        return at {
            api.connect(
                serverName.nativeMemoryAccess!!.nativeAddress.toLong(),
                opening.serverName.length,
                scid.nativeMemoryAccess!!.nativeAddress.toLong(),
                QUIC_ISSUED_CONN_ID_LEN,
                primary.address,
                primary.length,
                serverAddr.address,
                serverAddr.length,
                clientCfg,
            )
        }.also {
            serverName.freeNativeMemory()
            scid.freeNativeMemory()
        }
    }

    private fun newServer(
        random: Random,
        config: QuicheConfig = serverCfg,
    ): QuicheConn {
        val scid = testScid(bufferFactory, random)
        val primary = clientAddrs.first()
        val made =
            at {
                api.accept(
                    scid.nativeMemoryAccess!!.nativeAddress.toLong(),
                    QUIC_ISSUED_CONN_ID_LEN,
                    0L,
                    0,
                    serverAddr.address,
                    serverAddr.length,
                    primary.address,
                    primary.length,
                    config,
                )
            }
        scid.freeNativeMemory()
        return (made as QuicheAccept.Made).conn
    }

    /** How far each connection's clock runs ahead of [now]: see [bringTimerForward]. */
    private val leads = mutableMapOf<QuicheConn, Duration>()

    private fun lead(conn: QuicheConn): Duration = leads.getOrElse(conn) { Duration.ZERO }

    /** How long the pair's clock has run. */
    val elapsed: Duration
        get() = now

    /**
     * [conn]'s own clock reads [at] on the pair's timeline from here on, whatever the other connection's reads: a
     * recording's replay drives each end on the clock it recorded.
     */
    fun clockAt(
        conn: QuicheConn,
        at: Duration,
    ) {
        leads[conn] = at - now
    }

    /** Run [block] with quiche's clock on this thread pinned to [now] plus [lead]. */
    private inline fun <T> at(
        lead: Duration = Duration.ZERO,
        block: () -> T,
    ): T {
        api.setThreadVirtualTimeNanos((now + lead).inWholeNanoseconds)
        try {
            return block()
        } finally {
            api.clearThreadVirtualTime()
        }
    }

    /**
     * Move the clock on by [span], firing each quiche timer of the [firing] connections as it falls due; [fired] runs
     * after each, at the time it fell due, as a driver's timer handler would.
     */
    fun elapse(
        span: Duration,
        firing: List<QuicheConn> = listOf(client, server),
        fired: (QuicheConn) -> Unit = {},
    ) {
        val until = now + span
        while (true) {
            val (due, conn) =
                firing
                    .mapNotNull { conn -> at(lead(conn)) { api.connTimeout(conn) }?.let { now + it to conn } }
                    .minByOrNull { it.first }
                    ?.takeIf { it.first <= until }
                    ?: break
            now = due
            at(lead(conn)) { api.connOnTimeout(conn) }
            fired(conn)
        }
        now = until
    }

    /**
     * Run [conn]'s quiche timeout once, now, as a driver does when its deadline falls due. A timer quiche re-arms
     * already overdue waits for the caller's next pass, after it has sent what this one wrote.
     */
    fun runTimeout(conn: QuicheConn) {
        at(lead(conn)) { api.connOnTimeout(conn) }
    }

    /** Run [block] on [conn]'s clock: quiche calls a driver makes outside this class read the pair's time. */
    inline fun <T> onClock(
        conn: QuicheConn,
        block: () -> T,
    ): T = at(lead(conn), block)

    /** [conn]'s next timer. */
    fun timer(conn: QuicheConn): Timer =
        when (val span = at(lead(conn)) { api.connTimeout(conn) }) {
            null -> Timer.Unarmed
            else -> Timer.DueIn(span)
        }

    /**
     * Fire [conn]'s next timer now, without moving the pair's clock: [conn]'s own clock runs ahead of
     * the pair's by the wait it skipped, from here on. A peer whose retransmissions a scenario times
     * itself is driven this way.
     */
    fun bringTimerForward(conn: QuicheConn): Timer =
        timer(conn).also { timer ->
            when (timer) {
                Timer.Unarmed -> Unit
                is Timer.DueIn -> {
                    leads[conn] = lead(conn) + timer.span
                    at(lead(conn)) { api.connOnTimeout(conn) }
                }
            }
        }

    /** How [conn] stands: open, or which way it ended. */
    fun ending(conn: QuicheConn): Ending =
        when {
            at(lead(conn)) { api.connIsTimedOut(conn) } -> Ending.IdleTimeout
            at(lead(conn)) { api.connPeerError(conn) } != null -> Ending.ClosedByPeer
            at(lead(conn)) { api.connLocalError(conn) } != null -> Ending.ClosedLocally
            at(lead(conn)) { api.connIsClosed(conn) } -> Ending.ClosedLocally
            else -> Ending.Open
        }

    /** How long until [conn]'s next timer falls due, or null when none is armed. */
    fun nextTimer(conn: QuicheConn): Duration? = at(lead(conn)) { api.connTimeout(conn) }

    /** Packets [conn] received after a gap in the packet numbers, as `quiche_conn_recv_gaps` counts them. */
    fun recvGaps(conn: QuicheConn): Long = at(lead(conn)) { api.connRecvGaps(conn) }

    /** What [conn] counts of [stream]'s send side: `STREAM_COUNT_WRITTEN`, `_SENT` or `_ACKED`, kept across a reset. */
    fun streamSendCount(
        conn: QuicheConn,
        stream: QuicStreamId,
        which: Int,
    ): Long = at(lead(conn)) { api.connStreamSendCount(conn, stream.id, which) }

    /** Shuts down one [direction] of [stream] on [conn] with [error]: 0 read (STOP_SENDING), 1 write (RESET_STREAM). */
    fun streamShutdown(
        conn: QuicheConn,
        stream: QuicStreamId,
        direction: Int,
        error: Long,
    ): Int = at(lead(conn)) { api.connStreamShutdown(conn, stream, direction, error) }

    /** Sets [stream]'s scheduling on [conn]: [urgency] (lower first) and whether it shares its urgency's turns ([incremental]). */
    fun streamPriority(
        conn: QuicheConn,
        stream: QuicStreamId,
        urgency: Int,
        incremental: Boolean,
    ): Int = at(lead(conn)) { api.connStreamPriority(conn, stream, urgency, incremental) }

    /** Whether [conn]'s handshake has completed. */
    fun established(conn: QuicheConn): Boolean = at(lead(conn)) { api.connIsEstablished(conn) }

    /** Whether [conn]'s handshake is confirmed (RFC 9001 §4.1.2). */
    fun confirmed(conn: QuicheConn): Boolean = at(lead(conn)) { api.connIsHandshakeConfirmed(conn) }

    /** [conn] closes the connection with [error]; its CONNECTION_CLOSE is in its next [sends]. */
    fun closeWith(
        conn: QuicheConn,
        error: QuicError,
    ): Int = at(lead(conn)) { api.connClose(conn, error, 0L, 0) }

    private val sendEnds = mutableMapOf<QuicheConn, Int>()

    /**
     * What [conn]'s last `quiche_conn_send` in [sends] answered: [QUICHE_ERR_DONE] when it had
     * nothing more to send, any other negative code when quiche refused to send at all.
     */
    fun lastSendEnd(conn: QuicheConn): Int = sendEnds[conn] ?: QUICHE_ERR_DONE

    /** What one `quiche_conn_send` gave: a datagram and the time quiche's pacer wants it on the wire, or nothing. */
    sealed interface Written {
        data object Nothing : Written

        class One(
            val datagram: Datagram,
            /** The send info's `at`, on the pair's clock ([nowNanos]). */
            val dueNanos: Long,
        ) : Written
    }

    /** The pair's clock as [conn]'s quiche reads it, in nanoseconds: the time its send infos are stamped on. */
    fun nowNanos(conn: QuicheConn): Long = (now + lead(conn)).inWholeNanoseconds

    /** One datagram [from] writes now, with its pacer's time; [Written.Nothing] when quiche has none (or refuses: [lastSendEnd]). */
    fun sendOne(
        from: QuicheConn,
        room: Int = MAX_DATAGRAM,
        number: PacketNumber = PacketNumber.AsDrawn,
    ): Written {
        val n =
            at(lead(from)) {
                numbered(number) { api.connSend(from, datagram.nativeMemoryAccess!!.nativeAddress.toLong(), room, sendInfo) }
            }
        if (n <= 0) {
            sendEnds[from] = n
            return Written.Nothing
        }
        val clientSide = if (from == client) api.sendInfoFromAddr(sendInfo) else api.sendInfoToAddr(sendInfo)
        datagram.position(0)
        return Written.One(Datagram(datagram.readByteArray(n), endpointAt(api.sockAddrPort(clientSide))), api.sendInfoAtNanos(sendInfo))
    }

    /** Runs [write] with quiche told what [number] says of its packet number, and told nothing before and after. */
    private inline fun <T> numbered(
        number: PacketNumber,
        write: () -> T,
    ): T {
        if (number == PacketNumber.AsDrawn) return write()
        val told =
            when (skips) {
                PacketSkips.Untold ->
                    error("this quiche cannot be told where the recording skipped a packet number: run in jvmSimTest, with jvmSimSkips()")
                is PacketSkips.Told -> skips
            }
        told.tell(number)
        try {
            return write()
        } finally {
            told.tell(PacketNumber.AsDrawn)
        }
    }

    /** Every datagram [from] writes now, until quiche has nothing more to send (or refuses: [lastSendEnd]). */
    fun sends(from: QuicheConn): List<Datagram> =
        buildList {
            while (true) {
                val n = at(lead(from)) { api.connSend(from, datagram.nativeMemoryAccess!!.nativeAddress.toLong(), MAX_DATAGRAM, sendInfo) }
                if (n <= 0) {
                    sendEnds[from] = n
                    break
                }
                val clientSide = if (from == client) api.sendInfoFromAddr(sendInfo) else api.sendInfoToAddr(sendInfo)
                datagram.position(0)
                add(Datagram(datagram.readByteArray(n), endpointAt(api.sockAddrPort(clientSide))))
            }
        }

    /** Every datagram the client writes now for what leaves from its [endpoint], and for nothing else ([QuicheApi.connSendFrom]). */
    fun sendsFrom(endpoint: Int): List<Datagram> =
        buildList {
            val local = clientAddrs[endpoint]
            while (true) {
                val out = datagram.nativeMemoryAccess!!.nativeAddress.toLong()
                val n = at(lead(client)) { api.connSendFrom(client, out, MAX_DATAGRAM, local.address, local.length, sendInfo) }
                if (n <= 0) {
                    sendEnds[client] = n
                    break
                }
                datagram.position(0)
                add(Datagram(datagram.readByteArray(n), endpointAt(api.sockAddrPort(api.sendInfoFromAddr(sendInfo)))))
            }
        }

    /** A packet number of the path that carries on [conn]: `PATH_NEXT_NUMBER` or `PATH_ANSWERED_TO`. */
    fun pathAnswers(
        conn: QuicheConn,
        which: Int,
    ): Long = at(lead(conn)) { api.connPathAnswers(conn, which) }

    /** Hand [datagrams] to [to], each on the path its endpoint names, as the network would. */
    fun deliver(
        datagrams: List<Datagram>,
        to: QuicheConn,
    ) {
        for (d in datagrams) {
            val info = if (to == client) clientRecvInfos[d.clientEndpoint] else serverRecvInfos[d.clientEndpoint]
            datagram.position(0)
            datagram.writeBytes(d.bytes)
            at(lead(to)) { api.connRecv(to, datagram.nativeMemoryAccess!!.nativeAddress.toLong(), d.bytes.size, info) }
        }
    }

    /** Exchange every datagram both ways, losing none, until neither side has anything to send. */
    fun settle() {
        repeat(MAX_SETTLE_ROUNDS) {
            val toServer = sends(client)
            val toClient = sends(server)
            if (toServer.isEmpty() && toClient.isEmpty()) return
            deliver(toServer, server)
            deliver(toClient, client)
        }
        error("the pair was still exchanging datagrams after $MAX_SETTLE_ROUNDS rounds")
    }

    /**
     * Rounds of: the client sends, [oneWay] passes, the server receives what [carries] lets through and
     * answers, [oneWay] passes, the client receives what [carries] lets through — until a round in which
     * neither side sends.
     */
    fun exchange(
        oneWay: Duration,
        carries: (Datagram) -> Boolean,
    ) {
        repeat(MAX_SETTLE_ROUNDS) {
            val toServer = sends(client)
            elapse(oneWay)
            deliver(toServer.filter(carries), server)
            val toClient = sends(server)
            elapse(oneWay)
            deliver(toClient.filter(carries), client)
            if (toServer.isEmpty() && toClient.isEmpty()) return
        }
        error("the pair was still exchanging datagrams after $MAX_SETTLE_ROUNDS rounds")
    }

    /**
     * Run the handshake, losing nothing and with [oneWay] on every leg (so quiche has a round trip to
     * time its PTOs by), until the client completes it. The client's Finished is then waiting in its
     * next [sends], for the scenario to deliver or lose.
     */
    fun handshakeUpToTheClientsFinished(oneWay: Duration = DEFAULT_PATH_LATENCY) {
        repeat(MAX_SETTLE_ROUNDS) {
            if (established(client)) return
            val toServer = sends(client)
            elapse(oneWay)
            deliver(toServer, server)
            val toClient = sends(server)
            elapse(oneWay)
            deliver(toClient, client)
        }
        error("the client had not completed its handshake after $MAX_SETTLE_ROUNDS rounds")
    }

    /** Issue [conn]'s peer the spare connection IDs it may hold, [atMost] of them. */
    fun issueSpareCids(
        conn: QuicheConn,
        atMost: Int = Int.MAX_VALUE,
    ) {
        var issued = 0
        while (issued++ < atMost && at(lead(conn)) { api.connScidsLeft(conn) } > 0L) issueCid(conn)
    }

    /**
     * [conn] issues its peer one more connection ID. With none left to issue, quiche makes room by raising the frame's
     * Retire Prior To past [conn]'s oldest id still in use, which the peer must retire (RFC 9000 §5.1.2).
     */
    fun issueCid(conn: QuicheConn) {
        val rc = newScid(conn, retireIfNeeded = true)
        check(rc >= 0) { "quiche_conn_new_scid answered $rc" }
    }

    /** Asks for something the peer must answer, as a driver's keep-alive does. */
    fun ping(conn: QuicheConn) = at(lead(conn)) { api.connSendAckEliciting(conn) }

    /** [conn] hands quiche one more connection ID with [retireIfNeeded], answering quiche's return code. */
    fun newScid(
        conn: QuicheConn,
        retireIfNeeded: Boolean,
    ): Int {
        val scid = testScid(bufferFactory, cidRandom)
        val token = bufferFactory.allocate(STATELESS_RESET_TOKEN_LEN.bytes)
        repeat(STATELESS_RESET_TOKEN_LEN) { token.writeByte(cidRandom.nextInt(256).toByte()) }
        token.resetForRead()
        val rc =
            at(lead(conn)) {
                api.connNewScid(
                    conn,
                    scid.nativeMemoryAccess!!.nativeAddress.toLong(),
                    QUIC_ISSUED_CONN_ID_LEN,
                    token.nativeMemoryAccess!!.nativeAddress.toLong(),
                    retireIfNeeded,
                    seqOut.nativeMemoryAccess!!.nativeAddress.toLong(),
                )
            }
        scid.freeNativeMemory()
        token.freeNativeMemory()
        return rc
    }

    /** What quiche reports of [conn]'s own source ids ([QuicheApi.connOwnIds]). */
    fun ownIds(conn: QuicheConn): OwnIdFacts = at(lead(conn)) { api.connOwnIds(conn) }

    /** How many source ids [conn] holds ([QuicheApi.connActiveScids]). */
    fun activeScids(conn: QuicheConn): Int = at(lead(conn)) { api.connActiveScids(conn) }

    /** The client probes the path from its [endpoint] to the server. */
    fun probe(endpoint: Int): ProbeOutcome =
        at(lead(client)) {
            api.connProbePath(client, clientAddrs[endpoint].address, clientAddrs[endpoint].length, serverAddr.address, serverAddr.length)
        }

    /**
     * The client probes the path from its [endpoint] with `quiche_conn_probe_path_with`: the path assumes
     * [initialRttNanos] until it has a sample, and its challenge leaves past the congestion window.
     */
    fun probeWith(
        endpoint: Int,
        initialRttNanos: Long,
    ): ProbeOutcome =
        at(lead(client)) {
            api.connProbePathWith(
                client,
                clientAddrs[endpoint].address,
                clientAddrs[endpoint].length,
                serverAddr.address,
                serverAddr.length,
                initialRttNanos,
            )
        }

    /** Calls [block] on the client's clock with the sockaddrs between its [endpoint] and the server. */
    fun <T> between(
        endpoint: Int,
        block: (localAddr: Long, localLen: Int, peerAddr: Long, peerLen: Int) -> T,
    ): T =
        at(lead(client)) {
            block(clientAddrs[endpoint].address, clientAddrs[endpoint].length, serverAddr.address, serverAddr.length)
        }

    /** The client moves onto the path from its [endpoint]. */
    fun migrate(endpoint: Int): MigrateOutcome =
        at(lead(client)) {
            api.connMigrate(client, clientAddrs[endpoint].address, clientAddrs[endpoint].length, serverAddr.address, serverAddr.length)
        }

    /** What the client's path from its [endpoint] had in flight is resent on the active one. */
    fun requeue(endpoint: Int): Int =
        at(lead(client)) {
            api.connRequeuePath(client, clientAddrs[endpoint].address, clientAddrs[endpoint].length, serverAddr.address, serverAddr.length)
        }

    /** The destination id the client's path from its [endpoint] holds is retired. */
    fun retirePath(endpoint: Int): Int =
        at(lead(client)) {
            api.connRetirePathDcid(
                client,
                clientAddrs[endpoint].address,
                clientAddrs[endpoint].length,
                serverAddr.address,
                serverAddr.length,
            )
        }

    /** [conn] sends what its next PTO would, now, as a driver told of a usable network has it do. */
    fun probeNow(conn: QuicheConn): Int = at(lead(conn)) { api.connProbeNow(conn) }

    /** Asks what [stream] can take, which also lets quiche let go of a stream that is over. */
    fun capacity(
        conn: QuicheConn,
        stream: QuicStreamId,
    ): Long = at(lead(conn)) { api.connStreamCapacity(conn, stream) }

    /** One read of at most [atMost] bytes of [stream]. */
    fun readOnce(
        conn: QuicheConn,
        stream: QuicStreamId,
        atMost: Int,
    ): StreamRecvResult {
        val buf = bufferFactory.allocate(maxOf(atMost, 1).bytes)
        return try {
            at(lead(conn)) { api.connStreamRecv(conn, stream, buf.nativeMemoryAccess!!.nativeAddress.toLong(), atMost) }
        } finally {
            buf.freeNativeMemory()
        }
    }

    /** [conn] drops the DATAGRAM frames it queued and has not sent. */
    fun purgeDatagrams(conn: QuicheConn): Int = at(lead(conn)) { api.connDgramPurgeOutgoing(conn) }

    /** [conn] (the client unless named) retires the destination connection ID with sequence number [seq]. */
    fun retireDcid(
        seq: Long,
        conn: QuicheConn = client,
    ): Int = at(lead(conn)) { api.connRetireDcid(conn, seq) }

    /** Spare destination connection IDs [conn] holds. */
    fun spareDcids(conn: QuicheConn): Long = at(lead(conn)) { api.connAvailableDcids(conn) }

    /**
     * How [conn] has ended: open, or the error it is closing or closed with. A connection that has sent or
     * received a CONNECTION_CLOSE is not open even while it drains, before quiche reports it closed.
     */
    fun closed(conn: QuicheConn): String {
        val local = at(lead(conn)) { api.connLocalError(conn) }
        val peer = at(lead(conn)) { api.connPeerError(conn) }
        val isClosed = at(lead(conn)) { api.connIsClosed(conn) }
        return if (!isClosed && local == null && peer == null) {
            "open"
        } else {
            "${if (isClosed) "closed" else "closing"} local=$local peer=$peer"
        }
    }

    /** The peer's CONNECTION_CLOSE as [conn]'s quiche read it, and its reason phrase decoded as UTF-8. */
    fun peerClose(conn: QuicheConn): Pair<QuichePeerClose, String> {
        val buf: PlatformBuffer = bufferFactory.allocate(MAX_DATAGRAM.bytes)
        try {
            val close = at(lead(conn)) { api.connPeerClose(conn, buf.nativeMemoryAccess!!.nativeAddress.toLong(), MAX_DATAGRAM) }
            val length =
                when (close) {
                    is QuichePeerClose.Transport -> close.reasonLength
                    is QuichePeerClose.Application -> close.reasonLength
                    is QuichePeerClose.NotClosed -> 0
                }
            buf.position(0)
            return close to buf.readText(length)
        } finally {
            buf.freeNativeMemory()
        }
    }

    /** Start a key update on [conn] now (RFC 9001 section 6.1); false while quiche does not allow one. */
    fun initiateKeyUpdate(conn: QuicheConn): Boolean = at(lead(conn)) { api.connInitiateKeyUpdate(conn) }

    /** The key updates [conn] went through, started by either side. */
    fun keyUpdates(conn: QuicheConn): Long = at(lead(conn)) { api.connKeyUpdates(conn) }

    /** Source connection IDs [conn] may still issue to its peer. */
    fun scidsLeft(conn: QuicheConn): Long = at(lead(conn)) { api.connScidsLeft(conn) }

    /** How many paths [conn]'s path table holds. */
    fun pathCount(conn: QuicheConn): Long = at(lead(conn)) { api.connStats(conn)?.pathsCount } ?: 0L

    /** [conn]'s path table, one entry per path: validation state, active, packets sent / lost / retransmitted. */
    fun pathTable(conn: QuicheConn): String =
        (0 until pathCount(conn)).joinToString(" ") { idx ->
            val st = at(lead(conn)) { api.connPathStats(conn, idx) }
            "[$idx state=${st?.validationState} active=${st?.active} sent=${st?.sent} lost=${st?.lost} retrans=${st?.retrans}]"
        }

    /** [conn]'s first path as quiche reports it: its congestion window, its PMTU, the bytes it sent. */
    fun firstPath(conn: QuicheConn): QuicPathStats = at(lead(conn)) { api.connPathStats(conn, 0) } ?: error("the connection has no path")

    /** The path [conn] sends its data on now, as quiche reports it. */
    fun activePath(conn: QuicheConn): QuicPathStats =
        (0 until pathCount(conn)).firstNotNullOfOrNull { idx ->
            at(lead(conn)) { api.connPathStats(conn, idx) }?.takeIf { it.active }
        } ?: error("the connection has no active path")

    /** Which of its paths, in the order they were made, [conn] sends its data on now. */
    fun activePathIndex(conn: QuicheConn): Long =
        (0 until pathCount(conn)).first { idx -> at(lead(conn)) { api.connPathStats(conn, idx) }?.active == true }

    /** The longest DATAGRAM frame payload [conn] says it can send now; 0 when it can send none. */
    fun datagramRoom(conn: QuicheConn): Int = at(lead(conn)) { api.connDgramMaxWritableBytes(conn) }.coerceAtLeast(0)

    /** [conn] queues a DATAGRAM frame of [length] bytes; quiche's answer. */
    fun datagramSend(
        conn: QuicheConn,
        length: Int,
    ): Int {
        val buf = bufferFactory.allocate(length.bytes)
        return try {
            repeat(length) { buf.writeByte(it.toByte()) }
            at(lead(conn)) { api.connDgramSend(conn, buf.nativeMemoryAccess!!.nativeAddress.toLong(), length) }
        } finally {
            buf.freeNativeMemory()
        }
    }

    /** The length of the DATAGRAM frame payload [conn] reads now; 0 when none arrived. */
    fun datagramReceived(conn: QuicheConn): Int {
        val buf = bufferFactory.allocate(MAX_DATAGRAM.bytes)
        return try {
            when (val r = at(lead(conn)) { api.connDgramRecv(conn, buf.nativeMemoryAccess!!.nativeAddress.toLong(), MAX_DATAGRAM) }) {
                is StreamRecvResult.Data -> r.bytesRead
                else -> 0
            }
        } finally {
            buf.freeNativeMemory()
        }
    }

    /** Drain [conn]'s path events, each with the client endpoint it concerns. */
    fun pathEvents(conn: QuicheConn): List<String> =
        buildList {
            while (true) {
                val type =
                    at(lead(conn)) {
                        api.connPathEventNext(
                            conn,
                            eventLocal.nativeMemoryAccess!!.nativeAddress.toLong(),
                            eventLocalLen.nativeMemoryAccess!!.nativeAddress.toLong(),
                            eventPeer.nativeMemoryAccess!!.nativeAddress.toLong(),
                            eventPeerLen.nativeMemoryAccess!!.nativeAddress.toLong(),
                        )
                    } ?: break
                val clientSide = if (conn == client) eventLocal else eventPeer
                add("$type(endpoint ${endpointAt(api.sockAddrPort(clientSide.nativeMemoryAccess!!.nativeAddress.toLong()))})")
            }
        }

    fun streamSend(
        conn: QuicheConn,
        stream: QuicStreamId,
        text: String,
        fin: Boolean,
    ): Int {
        val buf = bufferFactory.allocate((maxOf(text.length, 1)).bytes)
        return try {
            buf.writeText(text, Utf8.Strict)
            buf.resetForRead()
            at(lead(conn)) { api.connStreamSend(conn, stream, buf.nativeMemoryAccess!!.nativeAddress.toLong(), text.length, fin).result }
        } finally {
            buf.freeNativeMemory()
        }
    }

    /** What [conn] can read from [stream] now: its bytes, and whether they end it. */
    fun readAll(
        conn: QuicheConn,
        stream: QuicStreamId,
    ): Pair<Int, Boolean> = readText(conn, stream).let { (text, fin) -> text.length to fin }

    /** What [conn] can read from [stream] now, as text, and whether it ends the stream. */
    fun readText(
        conn: QuicheConn,
        stream: QuicStreamId,
    ): Pair<String, Boolean> {
        val buf: PlatformBuffer = bufferFactory.allocate(READ_CHUNK.bytes)
        try {
            val text = StringBuilder()
            while (true) {
                buf.position(0)
                when (
                    val r =
                        at(
                            lead(conn),
                        ) { api.connStreamRecv(conn, stream, buf.nativeMemoryAccess!!.nativeAddress.toLong(), READ_CHUNK) }
                ) {
                    is StreamRecvResult.Data -> {
                        buf.position(0)
                        text.append(buf.readText(r.bytesRead))
                        if (r.fin) return text.toString() to true
                        if (r.bytesRead == 0) return text.toString() to false
                    }
                    else -> return text.toString() to false
                }
            }
        } finally {
            buf.freeNativeMemory()
        }
    }

    private fun endpointAt(port: Int): Int =
        (port - CLIENT_PORT).also { check(it in clientAddrs.indices) { "port $port is none of the client's endpoints" } }

    fun close() {
        api.connFree(client)
        api.connFree(server)
        api.configFree(clientCfg)
        api.configFree(serverCfg)
        (clientRecvInfos + serverRecvInfos).forEach(api::recvInfoFree)
        api.sendInfoFree(sendInfo)
        listOf(datagram, seqOut, eventLocal, eventLocalLen, eventPeer, eventPeerLen).forEach { it.freeNativeMemory() }
        clientAddrs.forEach { it.free() }
        serverAddr.free()
    }

    companion object {
        suspend fun open(
            env: MigrationSimEnv,
            options: QuicClientOptions = migrationSimOptions(),
            /** Extra settings for the client's config, applied before it connects (e.g. `configLogKeys`). */
            configureClient: (QuicheConfig) -> Unit = {},
            /** The server's options, when a scenario's two ends differ. */
            serverOptions: QuicServerOptions = options.forServer(),
            /** What each end advertises it receives and probes up to, where it is not its options' size. */
            ceilings: Map<QuicRole, ReceiveCeiling> = emptyMap(),
            opening: PairOpening = PairOpening.Plain,
            /** The address of each client endpoint: one for all, so that they differ in the port alone, unless a scenario says otherwise. */
            clientHost: (Int) -> String = { "127.0.0.1" },
            /** As [configureClient], for the server's config. */
            configureServer: (QuicheConfig) -> Unit = {},
        ): QuichePairByHand =
            QuichePairByHand(
                env,
                (0 until CLIENT_ENDPOINTS).map {
                    UdpSocket
                        .resolve(
                            Host(clientHost(it)),
                            Port(CLIENT_PORT + it),
                        ).getOrElse { error("$it") }
                },
                UdpSocket.resolve(Host("127.0.0.1"), Port(SERVER_PORT)).getOrElse { error("$it") },
                options,
                serverOptions,
                configureClient,
                configureServer,
                ceilings,
                opening,
            )

        /** Local endpoints the client can send from: the one it connects from, then one per probe. */
        const val CLIENT_ENDPOINTS = 16

        private const val QUICHE_V1 = 0x00000001
        private const val CLIENT_PORT = 42900
        private const val SERVER_PORT = 42950
        private const val RESET_TOKEN_BYTES = 16
        private const val CLIENT_SEED = 0x434C49L
        private const val SERVER_SEED = 0x535256L
        private const val CID_SEED = 0x434944L
        const val MAX_DATAGRAM = 9000
        private const val READ_CHUNK = 65536
        private const val SOCKADDR_STORAGE_SIZE = 128
        private const val STATELESS_RESET_TOKEN_LEN = 16

        // The core's own `Handshake.GROWTH` and `MAX_CEILING_NANOS`.
        private const val CEILING_GROWTH = 3
        private const val CEILING_MAX_NANOS = 3_600_000_000_000L
        private const val MAX_SETTLE_ROUNDS = 64
    }
}
