package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.quic.quiche.withPort
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Orders of events other libraries' suites force, on the virtual pair: each test names its order and asserts what the connection
 * does afterwards. Gap numbers are those of the survey (`quic-scenarios-from-others`, section 2).
 */
class ScenarioMovesVirtualTests {
    /**
     * Gap 3, RFC 9001 section 6: a key update begins in the same pass as a move, and the first datagram sent with the new keys is
     * lost. The move still lands, the update completes and the echo is whole.
     */
    @Test
    fun aKeyUpdateAndAMoveInOnePassWithTheFirstNewKeyDatagramLostBothComplete() =
        VirtualPair.with(scenarioOptions) { pair ->
            serveEchoes(pair)
            val moves = LandedMoves(this, pair)
            var warm = 0
            launch { warm = pair.requestOnce(ECHO) }
            pair.runUntil(within = 5.seconds) { warm > 0 }
            pair.runFor(1.seconds)
            val updatesBefore = pair.clientKeyUpdates()
            assertTrue(pair.clientInitiatesKeyUpdate(), "quiche refused to start the update on a confirmed, acknowledged connection")
            pair.lose(End.Client, 1)
            pair.moveNow()
            pair.runUntil(within = 10.seconds) { moves.count >= 1 }
            var echoed = 0
            launch { echoed = pair.requestOnce(ECHO) }
            pair.runUntil(within = 10.seconds) { echoed > 0 }
            moves.stop()
            assertEquals(ECHO, echoed)
            assertTrue(pair.clientKeyUpdates() > updatesBefore, "the update did not complete: ${pair.clientKeyUpdates()}")
            assertIs<EdgeEnd.Open>(pair.client.connection.end())
        }

    /**
     * Gap 8, RFC 9000 section 9.3: a datagram the client sent from its old address, with a lower packet number than one the server has
     * since read from the new address, arrives late. The server does not follow the old address back: what it sends from then on
     * goes to the new address.
     */
    @Test
    fun aLateDatagramFromTheOldAddressDoesNotSendTheServerBack() =
        VirtualPair.with(scenarioOptions) { pair ->
            serveEchoes(pair)
            pair.runFor(1.seconds)
            val old = pair.clientAddress()
            val moved = old.withPort(old.port + 7)
            pair.hold(End.Client)
            var first = 0
            launch { first = pair.requestOnce(ECHO) }
            pair.runFor(1.milliseconds)
            val late = pair.takeHeldDatagrams(End.Client)
            assertTrue(late.isNotEmpty(), "the client sent nothing for the first request")
            pair.unbound += old
            pair.natSees = { moved }
            var second = 0
            launch { second = pair.requestOnce(ECHO) }
            pair.runUntil(within = 5.seconds) { second > 0 }
            val before = pair.repliedTo.size
            pair.deliverNow(late)
            pair.runUntil(within = 5.seconds) { first > 0 }
            pair.runFor(2.seconds)
            val after = pair.repliedTo.drop(before)
            assertEquals(ECHO, first)
            assertTrue(after.isNotEmpty(), "the late datagram was not even answered")
            assertEquals(emptyList(), after.filter { it.address == old }.map { it.size }, "the server sent toward the old address again")
        }

    /**
     * Gap 6, RFC 9000 section 5.1.2: a datagram the client sent on the connection id it was then using, from an address the
     * server has never seen, reaches the server only after the client moved and retired that id. The connection is untouched: the
     * server answers the new address at most three times what it received, and the client's echoes go on.
     */
    @Test
    fun aLateDatagramOnARetiredIdFromAnUnseenAddressLeavesTheConnectionWhole() =
        VirtualPair.with(scenarioOptions) { pair ->
            serveEchoes(pair)
            val moves = LandedMoves(this, pair)
            pair.runFor(1.seconds)
            val real = pair.clientAddress()
            val unseen = real.withPort(real.port + 500)
            pair.link.rebind(End.Client, unseen)
            pair.hold(End.Client)
            launch { pair.requestOnce(ECHO) }
            pair.runFor(1.milliseconds)
            val late = pair.takeHeldDatagrams(End.Client)
            pair.link.unbind(End.Client)
            assertTrue(late.isNotEmpty(), "the client sent nothing on its id")
            pair.moveNow()
            pair.runUntil(within = 10.seconds) { moves.count >= 1 }
            pair.runFor(2.seconds)
            pair.deliverNow(late)
            pair.runFor(2.seconds)
            var echoed = 0
            launch { echoed = pair.requestOnce(ECHO) }
            pair.runUntil(within = 10.seconds) { echoed > 0 }
            moves.stop()
            assertEquals(ECHO, echoed)
            assertIs<EdgeEnd.Open>(pair.client.connection.end())
            pair.assertWithinThreeTimes(unseen)
        }

    /**
     * Gap 10, RFC 9000 section 18.2: the server's `max_udp_payload_size` is 1252. The client sends nothing larger on its first path
     * nor on the path of a move, whichever size its own ceiling and its probing would reach.
     */
    @Test
    fun noDatagramLargerThanThePeersMaxUdpPayloadLeavesOnAPathAfterAMove() =
        VirtualPair.with(
            scenarioOptions.sizedBy(DatagramSize.Probed),
            serverOptions = { it.withMaxUdpPayloadSize(PEER_MAX.bytes) },
        ) { pair ->
            serveEchoes(pair)
            val moves = LandedMoves(this, pair)
            var echoed = 0
            launch { echoed = pair.requestOnce(LARGE_REQUEST) }
            pair.runUntil(within = 5.seconds) { echoed > 0 }
            pair.moveNow()
            pair.runUntil(within = 10.seconds) { moves.count >= 1 }
            echoed = 0
            launch { echoed = pair.requestOnce(LARGE_REQUEST) }
            pair.runUntil(within = 10.seconds) { echoed > 0 }
            pair.runFor(5.seconds)
            moves.stop()
            val biggest = pair.sentBy(End.Client).maxOf { it.bytes.size }
            assertEquals(LARGE_REQUEST, echoed)
            assertTrue(biggest <= PEER_MAX, "the client sent a datagram of $biggest bytes to a peer that takes $PEER_MAX")
        }

    /**
     * Gap 13: the new socket cannot take a write for a second, as a cellular radio waking up: what it is given is lost, as every io
     * loses a second socket's refusal. The old path carries meanwhile; once the socket takes writes the next probe lands the move
     * within [LANDS_AFTER], and the client stays open throughout.
     */
    @Test
    fun aMoveWhoseNewSocketCannotWriteForASecondLandsOnceItCan() =
        VirtualPair.with(scenarioOptions) { pair ->
            serveEchoes(pair)
            pair.runFor(1.seconds)
            pair.secondSocketFull = true
            pair.moveNow()
            val blockedAt = pair.now()
            var meanwhile = 0
            launch { meanwhile = pair.requestOnce(ECHO) }
            pair.runUntil(within = 5.seconds) { meanwhile > 0 }
            assertEquals(ECHO, meanwhile, "the old path did not carry while the new socket was blocked")
            pair.runFor(BLOCKED)
            assertEquals(-1L, pair.promotedAt, "the move landed through a socket that took no write")
            val freedAt = pair.now()
            pair.secondSocketFull = false
            pair.runUntil(within = LANDS_AFTER) { pair.promotedAt > 0 }
            println(
                "[blocked-probe] landed ${millis(pair.now() - freedAt)} ms after the socket took writes (blocked at ${millis(
                    freedAt - blockedAt,
                )} ms)",
            )
            var after = 0
            launch { after = pair.requestOnce(ECHO) }
            pair.runUntil(within = 5.seconds) { after > 0 }
            assertEquals(ECHO, after)
            assertIs<EdgeEnd.Open>(pair.client.connection.end())
        }

    private companion object {
        const val ECHO = 600
        const val PEER_MAX = 1252
        const val LARGE_REQUEST = 200_000
        val BLOCKED = 1.seconds
        val LANDS_AFTER = 5.seconds
    }
}
