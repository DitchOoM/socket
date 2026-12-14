package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.sim.QuicheKeyUpdateHooks
import com.ditchoom.quic.quiche.sim.QuicheSimLibrary
import com.ditchoom.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * What only the simulation library can reach of RFC 9001 section 6: a peer that updates twice before the first update is
 * acknowledged (`quiche_sim_force_key_update` skips section 6.1's rules), and the AEAD limits of section 6.6, brought to a
 * few packets (`quiche_sim_set_aead_limits`). Runs in `jvmSimTest`; the production library has neither hook. The rest of
 * section 6 is [KeyUpdateTestSuite], on every platform.
 */
class SimKeyUpdateTests {
    private val env = jvmMigrationSimEnv()
    private val hooks: QuicheKeyUpdateHooks =
        run {
            loadQuicheApi()
            QuicheSimLibrary.keyUpdateHooks()
        }

    @Test
    fun aPeerThatUpdatesTwiceBeforeAnAcknowledgementIsClosedWithKeyUpdateError() =
        withPair { pair ->
            pair.connected()
            assertTrue(hooks.forceKeyUpdate(pair.client.handle), "the first update")
            pair.streamSend(pair.client, UP, "first", fin = false)
            val first = pair.sends(pair.client)
            assertTrue(hooks.forceKeyUpdate(pair.client.handle), "the second, before the server could acknowledge the first")
            pair.streamSend(pair.client, UP, "second", fin = false)
            val second = pair.sends(pair.client)
            pair.elapse(DEFAULT_PATH_LATENCY)
            pair.deliver(first + second, pair.server)
            val closed = pair.closed(pair.server)
            assertTrue("local=" in closed && "KeyUpdateError" in closed, "the server closes with KEY_UPDATE_ERROR: $closed")
            pair.elapse(DEFAULT_PATH_LATENCY)
            pair.deliver(pair.sends(pair.server), pair.client)
            val (close, _) = pair.peerClose(pair.client)
            assertIs<QuichePeerClose.Transport>(close)
            assertEquals(QuicError.KeyUpdateError, close.error)
        }

    @Test
    fun aKeyIsReplacedBeforeItReachesItsConfidentialityLimitAndTheTransferGoesOn() =
        withPair { pair ->
            pair.connected()
            // A key is replaced at half the limit, here every 200 packets (a flight is under 60), so a megabyte each way
            // crosses several keys.
            hooks.setAeadLimits(confidentiality = 400, integrity = INTEGRITY_FAR)
            try {
                pair.transferBoth(1024 * 1024)
            } finally {
                hooks.clearAeadLimits()
            }
            assertTrue(pair.keyUpdates(pair.client) >= 3, "the transfer crossed several updates: ${pair.keyUpdates(pair.client)}")
            assertEquals(pair.keyUpdates(pair.client), pair.keyUpdates(pair.server), "both sides went through the same updates")
            assertEquals("open", pair.closed(pair.client))
            assertEquals("open", pair.closed(pair.server))
        }

    @Test
    fun aKeyAtItsConfidentialityLimitThatCannotBeReplacedClosesTheConnectionWithAeadLimitReached() =
        withPair { pair ->
            pair.connected()
            hooks.setAeadLimits(confidentiality = 5, integrity = INTEGRITY_FAR)
            try {
                // The server acknowledges nothing: the first update starts at the key's half, and no packet of its key is ever
                // acknowledged, so the second may not start and the key reaches its limit.
                pair.streamSend(pair.client, UP, "k".repeat(64 * 1024), fin = false)
                val sent = pair.sends(pair.client)
                assertTrue(sent.size >= 3, "the client sent ${sent.size} datagrams")
                val closed = pair.closed(pair.client)
                assertTrue("local=" in closed && "AeadLimitReached" in closed, "the client closes with AEAD_LIMIT_REACHED: $closed")
                pair.elapse(DEFAULT_PATH_LATENCY)
                pair.deliver(sent, pair.server)
            } finally {
                hooks.clearAeadLimits()
            }
            val (close, _) = pair.peerClose(pair.server)
            assertIs<QuichePeerClose.Transport>(close)
            assertEquals(QuicError.AeadLimitReached, close.error)
        }

    @Test
    fun packetsThatFailAuthenticationCloseTheConnectionAtTheIntegrityLimit() =
        withPair { pair ->
            pair.connected()
            hooks.setAeadLimits(confidentiality = CONFIDENTIALITY_FAR, integrity = 3)
            try {
                repeat(2) { forge(pair) }
                assertEquals("open", pair.closed(pair.server), "two forged packets are under the limit")
                forge(pair)
                val closed = pair.closed(pair.server)
                assertTrue("local=" in closed && "AeadLimitReached" in closed, "the third closes with AEAD_LIMIT_REACHED: $closed")
            } finally {
                hooks.clearAeadLimits()
            }
            pair.elapse(DEFAULT_PATH_LATENCY)
            pair.deliver(pair.sends(pair.server), pair.client)
            val (close, _) = pair.peerClose(pair.client)
            assertIs<QuichePeerClose.Transport>(close)
            assertEquals(QuicError.AeadLimitReached, close.error)
        }

    /** A 1-RTT packet of the client with its authentication tag changed, as an attacker's forgery reaches the server. */
    private fun forge(pair: QuichePairByHand) {
        pair.streamSend(pair.client, UP, "forged", fin = false)
        val sent = pair.sends(pair.client)
        assertTrue(sent.isNotEmpty())
        val bytes = sent.first().bytes.copyOf()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0x55).toByte()
        pair.deliver(listOf(QuichePairByHand.Datagram(bytes, sent.first().clientEndpoint)), pair.server)
    }

    private fun QuichePairByHand.connected() {
        handshakeUpToTheClientsFinished()
        exchange(DEFAULT_PATH_LATENCY) { true }
    }

    private fun QuichePairByHand.transferBoth(bytes: Int) {
        val chunk = "k".repeat(64 * 1024)
        var sentUp = 0
        var sentDown = 0
        var gotUp = 0
        var gotDown = 0
        repeat(MAX_ROUNDS) {
            if (sentUp <
                bytes
            ) {
                sentUp +=
                    streamSend(client, UP, chunk.substring(0, minOf(chunk.length, bytes - sentUp)), fin = false).coerceAtLeast(0)
            }
            if (sentDown <
                bytes
            ) {
                sentDown +=
                    streamSend(server, DOWN, chunk.substring(0, minOf(chunk.length, bytes - sentDown)), fin = false).coerceAtLeast(0)
            }
            exchange(DEFAULT_PATH_LATENCY) { true }
            gotUp += readAll(server, UP).first
            gotDown += readAll(client, DOWN).first
            if (gotUp == bytes && gotDown == bytes) return
        }
        error(
            "the server read $gotUp of $bytes and the client $gotDown (sent $sentUp, $sentDown); client ${closed(
                client,
            )}, server ${closed(server)}",
        )
    }

    private fun withPair(run: suspend (QuichePairByHand) -> Unit) =
        recordedTest {
            val pair = QuichePairByHand.open(env, migrationSimOptions())
            try {
                run(pair)
            } finally {
                pair.close()
            }
        }

    private companion object {
        val UP = QuicStreamId(0)
        val DOWN = QuicStreamId(3)
        const val MAX_ROUNDS = 400
        const val INTEGRITY_FAR = 1L shl 52
        const val CONFIDENTIALITY_FAR = 1L shl 23
    }
}
