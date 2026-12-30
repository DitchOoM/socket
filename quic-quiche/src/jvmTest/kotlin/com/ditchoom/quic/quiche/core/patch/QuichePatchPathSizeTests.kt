package com.ditchoom.quic.quiche.core.patch

import com.ditchoom.buffer.bytes
import com.ditchoom.quic.DatagramOptions
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.MigrateOutcome
import com.ditchoom.quic.quiche.ProbeOutcome
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuichePairByHand
import com.ditchoom.quic.quiche.ReceiveCeiling
import com.ditchoom.quic.quiche.jvmMigrationSimEnv
import com.ditchoom.quic.quiche.migrationSimOptions
import com.ditchoom.quic.tuning.CongestionControl
import com.ditchoom.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Regression guards for `0085-moved-path-probes-its-size`, `0086-size-that-vanished` and `0087-size-search-for-datagrams`, on a
 * real quiche pair under both recovery implementations: a path carries bulk data and DATAGRAM frames at whatever size its link
 * takes, whether the connection moved onto it or its link shrank under it, in both directions.
 */
class QuichePatchPathSizeTests {
    private val env = jvmMigrationSimEnv()

    /** CUBIC is quiche's `congestion` recovery, BBR2 its `gcongestion` one. */
    private val recoveries = listOf(CongestionControl.Cubic(), CongestionControl.Bbr2)

    /** What a link of 1440 and of 1280 bytes carries of UDP payload: over IPv4 (28 bytes of headers), then over IPv6 (48). */
    private val links = listOf(1440 - 28, 1440 - 48, 1280 - 28, 1280 - 48)

    /** Red without 0085: the client's full datagrams on the new path are 1452 bytes, and none arrives. */
    @Test
    fun anUploadGoesOnAfterAMoveToASmallerLink() = afterAMove { it.client }

    /** Red without 0085: the server's path to the client's new address sends 1452 bytes at once. */
    @Test
    fun aDownloadGoesOnAfterAMoveToASmallerLink() = afterAMove { it.server }

    /** Red without 0086: the size the path found stays, and no full datagram arrives again. */
    @Test
    fun anUploadGoesOnWhenItsLinkShrinks() = whenTheLinkShrinks { it.client }

    @Test
    fun aDownloadGoesOnWhenItsLinkShrinks() = whenTheLinkShrinks { it.server }

    /**
     * The link shrinks to 1400 bytes under a stream and DATAGRAMs in packets of about 1300: those arrive, and say nothing about the
     * stream's of 1452, of which none does. Red while any packet over 1200 bytes ended the count: the stream stood still for ever.
     */
    @Test
    fun aStreamGoesOnWhenOnlyTheDatagramsBesideItStillFit() =
        eachRecovery { recovery, pair, link ->
            link.transfer(pair.client, BULK)
            link.untilIdle()
            link.carries = 1400
            var arrived = 0
            link.beforeEachRound = { if (pair.datagramRoom(pair.client) >= MIDDLE) pair.datagramSend(pair.client, MIDDLE) }
            link.eachRound = { while (pair.datagramReceived(pair.server) > 0) arrived++ }
            assertEquals(BULK, link.transfer(pair.client, BULK), "$recovery: bytes that arrived in $BOUND, beside $arrived datagrams")
            assertTrue(arrived > 0, "$recovery: datagrams arrived")
        }

    /**
     * A NAT gives the client a new port in the middle of a download: the route is the same, and so is the size. Red while every new
     * address and port began at 1200 bytes.
     */
    @Test
    fun aNewPortOfThePeerKeepsTheSize() =
        rebound { recovery, pair, link ->
            link.transfer(pair.server, BULK)
            assertEquals(CONFIGURED.toLong(), link.size(pair.server), "$recovery: the size found")
            link.rebound = true
            val sizes = HashSet<Long>()
            link.eachRound = { sizes += link.size(pair.server) }
            assertEquals(BULK, link.transfer(pair.server, BULK), "$recovery: the download goes on")
            assertEquals(1L, pair.pathCount(pair.client), "the client knows of no move")
            assertEquals(setOf(CONFIGURED.toLong()), sizes, "$recovery: the server's sizes since")
            assertEquals(1L, pair.activePathIndex(pair.server), "$recovery: the server sends to the new port")
        }

    /** The new port is on a route that carries less after all: the count of lost sizes finds out. */
    @Test
    fun aNewPortOnASmallerRouteIsFoundOut() =
        rebound { recovery, pair, link ->
            link.transfer(pair.server, BULK)
            link.rebound = true
            link.carries = 1440 - 28
            assertEquals(BULK, link.transfer(pair.server, BULK), "$recovery: the download goes on")
        }

    /**
     * Somebody sends a copy of a client packet from an address of their own, and it comes first: to the server the client moved. Until that
     * address answers, a DATAGRAM of the old path's size is neither refused nor dropped, and once the client is heard again it goes out.
     */
    @Test
    fun aCopyFromAnotherAddressCostsNoDatagram() =
        eachRecovery { recovery, pair, link ->
            link.transfer(pair.server, BULK)
            pair.issueSpareCids(pair.server)
            pair.issueSpareCids(pair.client)
            link.untilIdle()
            val room = pair.datagramRoom(pair.server)
            assertTrue(room >= LARGE, "$recovery: the room before")
            pair.deliver(listOf(QuichePairByHand.Datagram(link.packetOf(SMALL).bytes, MOVED_TO)), pair.server)
            assertEquals(1L, pair.activePathIndex(pair.server), "$recovery: the server took it for a move")
            assertEquals(room, pair.datagramRoom(pair.server), "$recovery: the room while the new address did not answer")
            assertEquals(LARGE, pair.datagramSend(pair.server, LARGE))
            val toTheOther = pair.sends(pair.server).filter { it.clientEndpoint == MOVED_TO }
            val largest = toTheOther.maxOfOrNull { it.bytes.size } ?: 0
            assertTrue(largest <= SMALLEST, "$recovery: $largest bytes to an address nobody proved")
            pair.deliver(listOf(link.packetOf(SMALL)), pair.server)
            assertEquals(0L, pair.activePathIndex(pair.server), "$recovery: the client was heard again")
            pair.deliver(pair.sends(pair.server).filter { it.clientEndpoint == 0 }, pair.client)
            assertEquals(LARGE, pair.datagramReceived(pair.client), "$recovery: the datagram queued meanwhile")
        }

    /**
     * The first path was a jumbo one, or loopback. Every search after it is bounded: it asks for what an Ethernet link carries first and for the
     * ceiling only where that arrives. Red while it halved its way down from the ceiling.
     */
    @Test
    fun aSearchUnderAJumboCeilingIsNoLongerThanAnother() =
        recordedTest {
            for (recovery in recoveries) {
                for ((link, found) in listOf(1440 - 28 to 1440 - 28, JUMBO to JUMBO, 4000 to CONFIGURED)) {
                    staged(recovery, jumbo) { pair, wire ->
                        wire.transfer(pair.client, 4 * BULK)
                        assertEquals(JUMBO.toLong(), wire.size(pair.client), "$recovery: the first path's size")
                        wire.untilIdle()
                        wire.moves(link)
                        wire.sentOnMovedPath.clear()
                        wire.eachRound = { if (wire.size(pair.client) < found) pair.datagramSend(pair.client, TOO_LARGE) }
                        wire.runs(SEARCH_IN_TIME)
                        assertEquals(found.toLong(), wire.size(pair.client), "$recovery: the size on a link of $link")
                        val over = wire.sentOnMovedPath.count { it > SMALLEST }
                        assertTrue(over <= 2 * MOST_PROBES, "$recovery: $over probes of both ends on a link of $link")
                    }
                }
            }
        }

    /** Queue loss is not a size: two whole flights in a row are lost, larger packets then arrive, and the size stays. */
    @Test
    fun lostFlightsLeaveTheSizeAsItIs() =
        recordedTest {
            for (recovery in recoveries) {
                staged(recovery) { pair, link ->
                    assertEquals(BULK, link.transfer(pair.client, BULK))
                    link.untilIdle()
                    assertEquals(CONFIGURED.toLong(), pair.firstPath(pair.client).pmtu, "$recovery: the size found")
                    var flights = 2
                    link.loses = { flights-- > 0 }
                    assertEquals(BULK, link.transfer(pair.client, BULK), "$recovery: the rest arrives")
                    assertEquals(CONFIGURED.toLong(), pair.firstPath(pair.client).pmtu, "$recovery: the size after two lost flights")
                }
            }
        }

    /** Red without 0087: while a probe is out, quiche promises the probe's room, and a DATAGRAM of it fits no packet. */
    @Test
    fun aDatagramOfTheRoomQuicheNamesArrivesAtEveryStepOfTheSearch() =
        eachRecovery { recovery, pair, link ->
            link.transfer(pair.client, BULK)
            link.moves(1440 - 28)
            var sent = 0
            var arrived = 0
            link.eachRound = {
                assertEquals(pair.datagramRoom(pair.client), pair.datagramSend(pair.client, pair.datagramRoom(pair.client)))
                sent++
                while (pair.datagramReceived(pair.server) > 0) arrived++
            }
            assertEquals(3 * BULK, link.transfer(pair.client, 3 * BULK))
            link.eachRound = {}
            link.untilIdle()
            while (pair.datagramReceived(pair.server) > 0) arrived++
            assertEquals(sent, arrived, "$recovery: datagrams of the room quiche named that arrived")
            assertEquals(1440L - 28, link.size(pair.client), "$recovery: the size the search found")
        }

    /** A DATAGRAM queued for the size the path had is dropped once no packet carries it, and the next one arrives at once. */
    @Test
    fun aDatagramThatNoLongerFitsHoldsNoneBack() =
        eachRecovery { recovery, pair, link ->
            link.transfer(pair.client, BULK)
            link.untilIdle()
            link.prepares(1440 - 28)
            assertEquals(LARGE, pair.datagramSend(pair.client, LARGE))
            assertEquals(SMALL, pair.datagramSend(pair.client, SMALL))
            assertIs<MigrateOutcome.Migrated>(pair.migrate(MOVED_TO))
            link.rounds(1)
            assertEquals(SMALL, pair.datagramReceived(pair.server), "$recovery: the first datagram that arrived")
        }

    /**
     * An application that sends DATAGRAMs too large for a path it moved to, and nothing else, is refused each, so it sends too little for the
     * bytes to release a probe. Red without 0087: it stays at 1200 for ever.
     */
    @Test
    fun aMovedPathFindsItsSizeInTimeWhileDatagramsAreRefused() =
        eachRecovery { recovery, pair, link ->
            link.transfer(pair.client, BULK)
            link.untilIdle()
            link.moves(1440 - 28)
            link.sentOnMovedPath.clear()
            link.eachRound = { if (pair.datagramRoom(pair.client) < LARGE_FOR_1412) pair.datagramSend(pair.client, LARGE_FOR_1412) }
            link.runs(SEARCH_IN_TIME)
            assertTrue(pair.datagramRoom(pair.client) >= LARGE_FOR_1412, "$recovery: the room after $SEARCH_IN_TIME")
            val probes = link.sentOnMovedPath.count { it > SMALLEST }
            assertTrue(probes <= (SEARCH_IN_TIME / PROBE_EVERY).toInt(), "$recovery: $probes probes, more than one a second")
        }

    /** One DATAGRAM, long ago, wakes nobody: a connection that went quiet sends two probes more at most, each end, and then nothing. */
    @Test
    fun aConnectionThatStoppedUsingDatagramsIsNotWoken() =
        eachRecovery { recovery, pair, link ->
            link.transfer(pair.client, BULK)
            link.moves(1440 - 28)
            link.untilIdle()
            link.sentOnMovedPath.clear()
            assertEquals(SMALL, pair.datagramSend(pair.client, SMALL))
            link.runs(SEARCH_IN_TIME)
            val probes = link.sentOnMovedPath.count { it > SMALLEST }
            assertTrue(probes <= 2 * 2, "$recovery: $probes probes of both ends after one datagram")
            link.sentOnMovedPath.clear()
            link.runs(SEARCH_IN_TIME)
            assertEquals(emptyList(), link.sentOnMovedPath, "$recovery: a quiet connection")
        }

    /** The time is for datagrams: a connection that carried none adds nothing to a quiet path. */
    @Test
    fun aQuietPathOfAConnectionWithoutDatagramsSendsNoProbe() =
        eachRecovery { recovery, pair, link ->
            link.transfer(pair.client, BULK)
            link.moves(1440 - 28)
            link.runs(SEARCH_IN_TIME)
            assertEquals(0, link.sentOnMovedPath.count { it > SMALLEST }, "$recovery: probes on a quiet path")
        }

    /**
     * Large packets overtaken by small ones, all of one flight and three acknowledgements: three detections of loss, one round
     * trip. Red while a detection counted as a round.
     */
    @Test
    fun threeAcknowledgementsOfOneFlightAreOneRound() =
        eachRecovery { recovery, pair, link ->
            link.transfer(pair.client, BULK)
            link.untilIdle()
            val lost = pair.firstPath(pair.client).lost
            val flight = listOf(LARGE, SMALL, LARGE, SMALL, LARGE, SMALL, SMALL, SMALL).map { link.packetOf(it) }
            for (arrives in listOf(listOf(1, 3), listOf(5), listOf(6, 7))) {
                pair.deliver(arrives.map(flight::get), pair.server)
                pair.deliver(pair.sends(pair.server), pair.client)
                pair.sends(pair.client)
            }
            assertTrue(pair.firstPath(pair.client).lost >= lost + 3, "$recovery: the large ones were declared lost")
            assertEquals(CONFIGURED.toLong(), link.size(pair.client), "$recovery: the size after one flight overtook itself")
        }

    /** Three round trips that lose their large packet are a size that vanished; the same three, one of them only late, are not. */
    @Test
    fun aLargePacketThatArrivesAfterItWasDeclaredLostEndsTheCount() =
        recordedTest {
            for (recovery in recoveries) {
                for (late in listOf(false, true)) {
                    staged(recovery) { pair, link ->
                        link.transfer(pair.client, BULK)
                        link.untilIdle()
                        val first = link.losesItsLarge()
                        link.losesItsLarge()
                        if (late) {
                            pair.deliver(listOf(first), pair.server)
                            link.untilIdle()
                        }
                        assertEquals(CONFIGURED.toLong(), link.size(pair.client), "$recovery: after two rounds")
                        link.losesItsLarge()
                        val expected = if (late) CONFIGURED else SMALLEST
                        assertEquals(expected.toLong(), link.size(pair.client), "$recovery: after the third, one late: $late")
                    }
                }
            }
        }

    /**
     * Four seconds without radio in the middle of an upload cost one fallback and one climb: the size goes 1452, 1200, 1452, on
     * one probe, after what a new path sends before its first.
     */
    @Test
    fun anOutageCostsOneFallbackAndOneClimb() =
        eachRecovery { recovery, pair, link ->
            link.transfer(pair.client, BULK)
            link.untilIdle()
            val sizes = arrayListOf(link.size(pair.client))
            val began = pair.elapsed + OUTAGE_AFTER
            link.dead = { pair.elapsed in began..(began + OUTAGE) }
            var small = 0L
            var window = 0L
            var bytes = pair.firstPath(pair.client).sentBytes
            link.eachRound = {
                val now = pair.firstPath(pair.client).sentBytes
                window = maxOf(window, pair.firstPath(pair.client).cwnd)
                if (sizes.last() == SMALLEST.toLong()) small += now - bytes
                bytes = now
                link.size(pair.client).let { if (it != sizes.last()) sizes += it }
            }
            assertEquals(4 * BULK, link.transfer(pair.client, 4 * BULK), "$recovery: bytes that arrived in $BOUND")
            assertTrue(pair.elapsed > began + OUTAGE, "$recovery: the outage was inside the upload")
            assertEquals(listOf(1452L, 1200L, 1452L), sizes, "$recovery: the client's sizes")
            val climb = PROBE_AFTER + 2 * window
            assertTrue(small in 1..climb, "$recovery: $small bytes in datagrams of 1200, more than $climb")
        }

    /** Red while a probe outlived its search: one that arrives after the fallback put back a size the link lost. */
    @Test
    fun aProbeOfTheOldSearchSaysNothingAboutTheNew() =
        eachRecovery { recovery, pair, link ->
            link.carries = 1440 - 28
            // The probe that would raise the size found first is the last datagram the link takes: nothing after it tells of its loss.
            link.holds = { link.held.isNotEmpty() || link.size(pair.client) == FIRST_FOUND && it.bytes.size > FIRST_FOUND }
            link.dead = { link.held.isNotEmpty() }
            var probe = 0
            link.beforeEachRound = {
                if (link.held.isNotEmpty() && link.size(pair.client) == SMALLEST.toLong()) {
                    probe =
                        link.held
                            .first()
                            .bytes.size
                    pair.deliver(link.held.take(1), pair.server)
                    pair.deliver(pair.sends(pair.server), pair.client)
                    assertEquals(SMALLEST.toLong(), link.size(pair.client), "$recovery: the size after the old probe arrived")
                    link.carries = 1280 - 28
                    link.holds = { false }
                    link.held.clear()
                }
            }
            assertEquals(2 * BULK, link.transfer(pair.client, 2 * BULK), "$recovery: bytes that arrived in $BOUND")
            assertTrue(probe > FIRST_FOUND, "$recovery: a probe of the old search arrived after the fallback")
            assertTrue(link.size(pair.client) <= 1280 - 28, "$recovery: the size is one the link carries")
        }

    /** [body] with a client whose endpoints differ in the port alone, as behind a NAT. */
    private fun rebound(body: (CongestionControl, QuichePairByHand, Link) -> Unit) =
        recordedTest {
            for (recovery in recoveries) staged(recovery, clientHost = { "127.0.0.1" }) { pair, link -> body(recovery, pair, link) }
        }

    private fun eachRecovery(body: (CongestionControl, QuichePairByHand, Link) -> Unit) =
        recordedTest {
            for (recovery in recoveries) staged(recovery) { pair, link -> body(recovery, pair, link) }
        }

    private fun afterAMove(sender: (QuichePairByHand) -> QuicheConn) =
        recordedTest {
            for (recovery in recoveries) {
                for (size in links) {
                    staged(recovery) { pair, link ->
                        assertEquals(BULK, link.transfer(sender(pair), BULK), "$recovery: before the move")
                        link.untilIdle()
                        link.moves(size)
                        arrives(link, sender(pair), "$recovery, a move to a link of $size")
                        // The search is for the path's own size: its probes are few, and no other datagram is larger than the link.
                        val over = link.sentOnMovedPath.count { it > size }
                        assertTrue(over <= MOST_PROBES, "$recovery: $over datagrams over $size")
                    }
                }
            }
        }

    private fun whenTheLinkShrinks(sender: (QuichePairByHand) -> QuicheConn) =
        recordedTest {
            for (recovery in recoveries) {
                for (size in links) {
                    staged(recovery) { pair, link ->
                        assertEquals(BULK, link.transfer(sender(pair), BULK), "$recovery: before the link shrank")
                        link.untilIdle()
                        assertEquals(CONFIGURED.toLong(), pair.firstPath(sender(pair)).pmtu, "$recovery: the size found")
                        link.carries = size
                        arrives(link, sender(pair), "$recovery, a link that shrank to $size")
                    }
                }
            }
        }

    private fun arrives(
        link: Link,
        sender: QuicheConn,
        told: String,
    ) {
        assertEquals(BULK, link.transfer(sender, BULK), "$told: bytes that arrived in $BOUND of virtual time")
    }

    private suspend fun staged(
        recovery: CongestionControl,
        ceilings: Map<QuicRole, ReceiveCeiling> = emptyMap(),
        /** Another network, another address: what a move is to a server. */
        clientHost: (Int) -> String = { "127.0.0.${it + 1}" },
        body: (QuichePairByHand, Link) -> Unit,
    ) {
        val options: QuicClientOptions =
            migrationSimOptions()
                .withCongestionControl(recovery)
                .withPmtuDiscovery(PmtuDiscovery.Probing)
                .withDatagrams(DatagramSupport.Enabled(DatagramOptions.Default))
        val pair = QuichePairByHand.open(env, options, ceilings = ceilings, clientHost = clientHost)
        try {
            val link = Link(pair)
            link.untilIdle()
            body(pair, link)
        } finally {
            pair.close()
        }
    }

    /** The pair's link, [ONE_WAY] each way; a datagram over [carries] bytes is lost, as DF makes it, and so is a flight [loses] names. */
    private class Link(
        private val pair: QuichePairByHand,
    ) {
        var carries = Int.MAX_VALUE
        var loses: () -> Boolean = { false }

        /** Whether the link carries nothing now, either way. */
        var dead: () -> Boolean = { false }

        /** Which of the client's datagrams the link keeps in [held]. */
        var holds: (QuichePairByHand.Datagram) -> Boolean = { false }
        val held = ArrayList<QuichePairByHand.Datagram>()

        /** Whether a NAT on the way gave the client's first endpoint the port of [MOVED_TO], which the client cannot see. */
        var rebound = false
        var beforeEachRound: () -> Unit = {}
        var eachRound: () -> Unit = {}

        /** Every datagram either end sent on the path to [MOVED_TO]; a server sends on the old one until it hears from the new. */
        val sentOnMovedPath = ArrayList<Int>()
        private val streams = HashMap<QuicheConn, Long>()

        private fun carry(
            from: QuicheConn,
            to: QuicheConn,
        ): Boolean {
            val sent = pair.sends(from)
            sent.filter { it.clientEndpoint == MOVED_TO }.mapTo(sentOnMovedPath) { it.bytes.size }
            pair.elapse(ONE_WAY)
            val lost = dead() || sent.any { it.bytes.size > SMALLEST } && loses()
            val (kept, passed) = sent.partition { from == pair.client && holds(it) }
            held += kept
            if (!lost) pair.deliver(passed.filter { it.bytes.size <= carries }.mapNotNull { translated(it, from) }, to)
            return sent.isNotEmpty()
        }

        private fun translated(
            datagram: QuichePairByHand.Datagram,
            from: QuicheConn,
        ): QuichePairByHand.Datagram? =
            when {
                !rebound -> datagram
                from == pair.client -> QuichePairByHand.Datagram(datagram.bytes, MOVED_TO)
                // The NAT forgot the old port.
                datagram.clientEndpoint == MOVED_TO -> QuichePairByHand.Datagram(datagram.bytes, 0)
                else -> null
            }

        private fun round(): Boolean {
            beforeEachRound()
            val up = carry(pair.client, pair.server)
            val down = carry(pair.server, pair.client)
            eachRound()
            return down || up
        }

        fun rounds(count: Int) = repeat(count) { round() }

        /** [span] of virtual time, in which both ends send what they want to. */
        fun runs(span: Duration) = rounds((span / (ONE_WAY * 2)).toInt())

        /** The size [conn]'s active path sends at. */
        fun size(conn: QuicheConn): Long = pair.activePath(conn).pmtu

        /** The path to [MOVED_TO] is probed and answered, on a link that carries [size]. */
        fun prepares(size: Int) {
            pair.issueSpareCids(pair.server)
            pair.issueSpareCids(pair.client)
            untilIdle()
            carries = size
            assertIs<ProbeOutcome.Probed>(pair.probe(MOVED_TO))
            untilIdle()
        }

        fun moves(size: Int) {
            prepares(size)
            assertIs<MigrateOutcome.Migrated>(pair.migrate(MOVED_TO))
        }

        /** One packet of the client's, with one DATAGRAM of [length] bytes. */
        fun packetOf(length: Int): QuichePairByHand.Datagram {
            assertEquals(length, pair.datagramSend(pair.client, length))
            return pair.sends(pair.client).single()
        }

        /** A round trip in which the client's large packet is lost and three small ones after it arrive; the lost one. */
        fun losesItsLarge(): QuichePairByHand.Datagram {
            val large = packetOf(LARGE)
            val small = List(3) { packetOf(SMALL) }
            pair.elapse(ONE_WAY)
            pair.deliver(small, pair.server)
            carry(pair.server, pair.client)
            rounds(2)
            return large
        }

        fun untilIdle() {
            repeat(ROUNDS) {
                if (!round()) return
            }
            error("the pair was still exchanging datagrams after $ROUNDS rounds")
        }

        /** [from] writes [bytes] on a stream of its own; how many the other end read within [BOUND] of virtual time. */
        fun transfer(
            from: QuicheConn,
            bytes: Int,
        ): Int {
            val to = if (from == pair.client) pair.server else pair.client
            val first = if (from == pair.client) 0L else 1L
            val stream = QuicStreamId(streams.getOrDefault(from, first))
            streams[from] = stream.id + 4
            var left = bytes
            var read = 0
            repeat((BOUND / (ONE_WAY * 2)).toInt()) {
                if (left > 0) left -= pair.streamSend(from, stream, "x".repeat(minOf(left, CHUNK)), fin = false).coerceAtLeast(0)
                round()
                read += pair.readAll(to, stream).first
                if (read == bytes) return read
            }
            return read
        }
    }

    private companion object {
        val ONE_WAY = 40.milliseconds
        val BOUND = 20.seconds
        const val MOVED_TO = 1
        const val SMALLEST = 1200
        const val CONFIGURED = 1452
        const val BULK = 256 * 1024

        /** DATAGRAM payloads: one that only a packet over 1200 bytes carries, and one that every packet does. */
        const val LARGE = 1300
        const val SMALL = 100

        /** The first size a search from 1452 finds on a link of 1412: halfway to 1200. */
        const val FIRST_FOUND = 1326L

        /** Between [SMALL] and what 1400 bytes carry: in a packet over 1200 bytes. */
        const val MIDDLE = 1250

        /** Fits a packet of 1412 bytes and not one of 1370, the size found before it. */
        const val LARGE_FOR_1412 = 1360
        const val TOO_LARGE = 8950
        const val JUMBO = 8972
        val jumbo = listOf(QuicRole.Client, QuicRole.Server).associateWith { ReceiveCeiling.OfPath(JUMBO) }

        /** Three probes for each size that is lost and one for each that arrives, one a second, and the round trip each takes. */
        val SEARCH_IN_TIME = 30.seconds
        val PROBE_EVERY = 1.seconds

        val OUTAGE_AFTER = 200.milliseconds
        val OUTAGE = 4.seconds

        /** Twenty datagrams of 1452 bytes release the probe; what the window sends until its answer comes on top. */
        const val PROBE_AFTER = 20 * 1452
        const val CHUNK = 64 * 1024
        const val ROUNDS = 2000

        /** Three probes for each size lost and one for each that arrived, over the nine a search between 1200 and 1452 visits at most. */
        const val MOST_PROBES = 25
    }
}
