// Third-party notice: THIRD_PARTY_NOTICES/h3spec.md
package com.ditchoom.quic.quiche.core.conformance

import com.ditchoom.buffer.bytes
import com.ditchoom.quic.EarlyDataRule
import com.ditchoom.quic.QUIC_ISSUED_CONN_ID_LEN
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.DEFAULT_PATH_LATENCY
import com.ditchoom.quic.quiche.MigrateOutcome
import com.ditchoom.quic.quiche.PairOpening
import com.ditchoom.quic.quiche.PairSession
import com.ditchoom.quic.quiche.ProbeOutcome
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuichePairByHand
import com.ditchoom.quic.quiche.QuichePairByHand.Datagram
import com.ditchoom.quic.quiche.core.conn.PtoRule
import com.ditchoom.quic.quiche.core.inject.ClientHello
import com.ditchoom.quic.quiche.core.inject.EncryptedExtensions
import com.ditchoom.quic.quiche.core.inject.PacketInjector
import com.ditchoom.quic.quiche.core.testing.filesByName
import com.ditchoom.quic.quiche.core.testing.platformMigrationSimEnv
import com.ditchoom.quic.quiche.core.testing.removeScratchDirectory
import com.ditchoom.quic.quiche.core.testing.scratchDirectory
import com.ditchoom.quic.quiche.migrationSimOptions
import com.ditchoom.sansio.testkit.conformance.WorkMeter

/**
 * Runs one [PortedRow] against one [Peer] with the connection put in one [ConnState] first: a real quiche client and server
 * on one virtual clock, no socket, the forger's packet rewritten by the injector into the one the row names and sealed with
 * the forger's own keys; what the peer under test did read from quiche's `local_error` and from the datagrams it sent.
 */
internal object H3SpecPortedRowRunner {
    private val oneWay = DEFAULT_PATH_LATENCY
    private const val ORIGINAL = 0
    private const val MOVED = 1
    private const val KEY_LOG = "peer.keys"
    private const val ROUNDS = 64

    /** Every datagram the pair's two ends send, kept by sender: what the forger sent already says where its crypto stream ends. */
    private class Tap(
        val pair: QuichePairByHand,
    ) {
        private val sent = mutableMapOf<QuicheConn, MutableList<Datagram>>()

        fun sends(conn: QuicheConn): List<Datagram> = pair.sends(conn).also { sent.getOrPut(conn) { mutableListOf() } += it }

        fun sentBy(conn: QuicheConn): List<ByteArray> = sent[conn].orEmpty().map { it.bytes }

        /** Both ends send until neither has anything to say, one way [oneWay] each. */
        fun settle() {
            repeat(ROUNDS) {
                val up = sends(pair.client)
                pair.elapse(oneWay)
                pair.deliver(up, pair.server)
                val down = sends(pair.server)
                pair.elapse(oneWay)
                pair.deliver(down, pair.client)
                if (up.isEmpty() && down.isEmpty()) return
            }
            error("the pair was still exchanging datagrams after $ROUNDS rounds")
        }
    }

    suspend fun observe(
        row: PortedRow,
        peer: Peer,
        state: ConnState,
    ): Observed = observe(row, row.forge, peer, state)

    /** [row] with [forge] in the place of its own (its broken one, for the red half). */
    suspend fun observe(
        row: PortedRow,
        forge: PortedForge,
        peer: Peer,
        state: ConnState,
    ): Observed {
        require(state in row.states) { "${row.id.source} is not played in the state $state" }
        val env = platformMigrationSimEnv()
        val api = env.api
        val dir = scratchDirectory("h3spec-ported-row")
        val early = forge is PortedForge.InPacket && forge.level == PacketInjector.Level.ZeroRtt
        val pair =
            if (early) {
                QuichePairByHand.open(
                    env,
                    configureClient = {
                        api.configLogKeys(it)
                        api.configEnableEarlyData(it)
                    },
                    serverOptions = migrationSimOptions().forServer().withEarlyDataRule(EarlyDataRule.Accepted),
                    opening = PairOpening(PtoRule.Rfc9002, PtoRule.Rfc9002, PairSession.Resumed),
                )
            } else {
                QuichePairByHand.open(env, configureClient = { api.configLogKeys(it) })
            }
        try {
            check(api.connSetKeylogPath(pair.client, "$dir/$KEY_LOG")) { "keylog path refused" }
            val tap = Tap(pair)
            val hello = tap.sends(pair.client)
            val injector = PacketInjector(hello.map { it.bytes }, QUIC_ISSUED_CONN_ID_LEN) { filesByName(dir)[KEY_LOG].orEmpty() }
            val under = if (peer == Peer.Server) pair.server else pair.client
            val sender = if (peer == Peer.Server) pair.client else pair.server
            val toPeer: List<Datagram>
            var before: QuicError? = null
            when {
                forge is PortedForge.Hello && peer == Peer.Server -> {
                    toPeer =
                        injector.rewriteClientHello(edit = { ClientHello.withExtensions(it, forge.toServer) }).map {
                            Datagram(it, hello.first().clientEndpoint)
                        }
                    pair.elapse(oneWay)
                }
                forge is PortedForge.Hello -> {
                    // The server's flight: the client gets its ServerHello, then the one Handshake packet the edited EncryptedExtensions ride in.
                    val (initials, handshakes) = serverFlight(pair, tap, injector, hello)
                    pair.deliver(initials, pair.client)
                    val rewritten =
                        injector.rewriteServerHandshake(
                            handshakes.map { it.bytes },
                        ) { EncryptedExtensions.withExtensions(it, forge.toClient) }
                    toPeer = listOf(Datagram(rewritten, handshakes.first().clientEndpoint))
                }
                forge is PortedForge.InPacket && forge.level == PacketInjector.Level.ZeroRtt -> {
                    check(pair.streamSend(pair.client, QuicStreamId(0), "early", fin = false) > 0) { "no early stream data was taken" }
                    val flight = hello + tap.sends(pair.client)
                    val context = ForgeContext(peer, 0)
                    toPeer =
                        flight.map { d ->
                            if ("0-RTT" in d.packetTypes) {
                                Datagram(injector.reseal(d.bytes, forge.level, forge.edit(context), peer.forger), d.clientEndpoint)
                            } else {
                                d
                            }
                        }
                    check(
                        toPeer.indices.any { toPeer[it].bytes !== flight[it].bytes },
                    ) { "the client sent no 0-RTT packet: ${flight.map { it.packetTypes }}" }
                    pair.elapse(oneWay)
                }
                forge is PortedForge.InPacket && forge.level == PacketInjector.Level.Handshake -> {
                    toPeer = handshakeFlight(pair, tap, injector, hello, peer, forge)
                }
                forge is PortedForge.InPacket -> {
                    pair.elapse(oneWay)
                    pair.deliver(hello, pair.server)
                    tap.settle()
                    pair.issueSpareCids(pair.server)
                    pair.issueSpareCids(pair.client)
                    tap.settle()
                    check(pair.confirmed(pair.client)) { "the client's handshake is not confirmed: ${pair.closed(pair.client)}" }
                    putIntoState(pair, tap, state, under)
                    before = api.connLocalError(under)
                    pair.ping(sender)
                    val out = tap.sends(sender)
                    val at = out.indexOfLast { "1-RTT" in it.packetTypes }
                    check(at >= 0) { "the forger sent no 1-RTT packet: ${out.map { it.packetTypes }}" }
                    val context = ForgeContext(peer, injector.cryptoEnd(tap.sentBy(sender), forge.level, peer.forger))
                    toPeer =
                        out.mapIndexed { i, d ->
                            if (i ==
                                at
                            ) {
                                Datagram(injector.reseal(d.bytes, forge.level, forge.edit(context), peer.forger), d.clientEndpoint)
                            } else {
                                d
                            }
                        }
                    pair.elapse(oneWay)
                }
                else -> error("unreachable")
            }
            pair.deliver(toPeer, under)
            val replies = tap.sends(under).map { it.bytes }
            // The engine is a real quiche pair on virtual time: what it did is the datagrams that crossed.
            WorkMeter.charge((toPeer.size + replies.size).toLong())
            return verdict(api, injector, under, peer, replies, before)
        } finally {
            pair.close()
            removeScratchDirectory(dir)
        }
    }

    /** The datagrams of the forger's handshake flight, one of its Handshake packets rewritten. */
    private fun handshakeFlight(
        pair: QuichePairByHand,
        tap: Tap,
        injector: PacketInjector,
        hello: List<Datagram>,
        peer: Peer,
        forge: PortedForge.InPacket,
    ): List<Datagram> =
        when (peer) {
            Peer.Server -> {
                // The client's Finished: it stays in its flight, the forged frames join it.
                H3SpecTransportRowRunner.completeHandshake(pair, hello)
                val flight = tap.sends(pair.client)
                val context = ForgeContext(peer, injector.cryptoEnd(flight.map { it.bytes }, forge.level, peer.forger))
                pair.elapse(oneWay)
                flight.map { d ->
                    if ("Handshake" in d.packetTypes) {
                        Datagram(injector.reseal(d.bytes, forge.level, forge.edit(context), peer.forger), d.clientEndpoint)
                    } else {
                        d
                    }
                }
            }
            Peer.Client -> {
                // The client gets the Initial packets first, so that it holds the keys the Handshake packets need.
                val (initials, handshakes) = serverFlight(pair, tap, injector, hello)
                pair.deliver(initials, pair.client)
                val context = ForgeContext(peer, injector.cryptoEnd(handshakes.map { it.bytes }, forge.level, peer.forger))
                val target = handshakes.first()
                handshakes.map { d ->
                    if (d ===
                        target
                    ) {
                        Datagram(injector.reseal(d.bytes, forge.level, forge.edit(context), peer.forger), d.clientEndpoint)
                    } else {
                        d
                    }
                }
            }
        }

    /** The server's first flight, once it read [hello]: its Initial packets and its Handshake packets, each as a datagram of its own. */
    private fun serverFlight(
        pair: QuichePairByHand,
        tap: Tap,
        injector: PacketInjector,
        hello: List<Datagram>,
    ): Pair<List<Datagram>, List<Datagram>> {
        pair.elapse(oneWay)
        pair.deliver(hello, pair.server)
        val parts = tap.sends(pair.server).flatMap { d -> injector.split(d.bytes).map { Datagram(it, d.clientEndpoint) } }
        pair.elapse(oneWay)
        return parts.filter { "Initial" in it.packetTypes } to parts.filter { "Handshake" in it.packetTypes }
    }

    private fun putIntoState(
        pair: QuichePairByHand,
        tap: Tap,
        state: ConnState,
        under: QuicheConn,
    ) {
        fun probeAndValidate() {
            check(pair.probe(MOVED) is ProbeOutcome.Probed) { "a spare id is held for the probe" }
            tap.settle()
        }
        when (state) {
            ConnState.Fresh -> Unit
            ConnState.AfterMove -> {
                probeAndValidate()
                check(
                    pair.migrate(MOVED) is MigrateOutcome.Migrated,
                ) { "the validated path takes the connection: ${pair.pathTable(pair.client)}" }
                tap.settle()
            }
            ConnState.WhileValidating -> {
                check(pair.probe(MOVED) is ProbeOutcome.Probed) { "a spare id is held for the probe" }
                val probes = tap.sends(pair.client)
                pair.elapse(oneWay)
                pair.deliver(probes, pair.server)
                // The answer to the challenge never arrives: the path is being validated when the forged packet comes.
                tap.sends(pair.server)
            }
            ConnState.AfterMoveBack -> {
                probeAndValidate()
                check(pair.migrate(MOVED) is MigrateOutcome.Migrated) { "the validated path takes the connection" }
                tap.settle()
                check(
                    pair.migrate(ORIGINAL) is MigrateOutcome.Migrated,
                ) { "the old path takes the connection back: ${pair.pathTable(pair.client)}" }
                tap.settle()
            }
            ConnState.Closing -> {
                check(pair.closeWith(under, QuicError.ApplicationError(CLOSING_APPLICATION_CODE)) == 0) { "the close was refused" }
                // Its CONNECTION_CLOSE leaves, and is lost: the forger does not know.
                tap.sends(under)
            }
        }
    }

    private fun verdict(
        api: QuicheApi,
        injector: PacketInjector,
        under: QuicheConn,
        peer: Peer,
        replies: List<ByteArray>,
        before: QuicError?,
    ): Observed {
        val wire = injector.closesIn(replies, peer.own).filterNot { it.frame.application }
        val local = api.connLocalError(under)
        return when {
            before != null && local?.code == before.code -> Observed.KeepsItsClose(before.code)
            wire.isNotEmpty() -> Observed.WireClose(wire.first().frame.code)
            local != null || api.connIsClosed(under) ->
                Observed.SilentClose((local ?: error("closed with no local error")).code)
            replies.isNotEmpty() -> Observed.Answered
            else -> Observed.Dropped
        }
    }
}
