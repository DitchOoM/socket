package com.ditchoom.quic.quiche

import com.ditchoom.buffer.bytes
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.tuning.CongestionControl
import com.ditchoom.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * RFC 9001 section 6 on a real quiche pair and a virtual clock (the pair is [QuichePairByHand]: nothing reaches a peer
 * unless the test hands it over), on each recovery implementation. A key update is started with the patched-in
 * `quiche_conn_initiate_key_update`; the peer answers on its own.
 *
 * What a pair of quiche connections cannot reach, the simulation library's tests do: an update before the previous one
 * is acknowledged, and the AEAD limits (`SimKeyUpdateTests`).
 */
abstract class KeyUpdateTestSuite {
    internal abstract fun simEnv(): MigrationSimEnv

    @Test
    fun aClientsUpdateMidTransferIsAnsweredAndNoByteIsLost() =
        eachRecovery { pair ->
            pair.connected()
            pair.transfer(pair.client, pair.server, UP, WARM_UP)
            assertEquals(0, pair.keyUpdates(pair.client), "nothing has updated yet")
            // The update falls between the two halves of the transfer, in both directions at once.
            pair.transferBoth(TOTAL) { round -> if (round == 1) assertTrue(pair.initiateKeyUpdate(pair.client), "the client may update") }
            assertEquals(1, pair.keyUpdates(pair.client), "the client updated once")
            assertEquals(1, pair.keyUpdates(pair.server), "the server followed it")
            assertEquals("open", pair.closed(pair.client))
            assertEquals("open", pair.closed(pair.server))
        }

    @Test
    fun aServersUpdateMidTransferIsAnsweredAndNoByteIsLost() =
        eachRecovery { pair ->
            pair.connected()
            pair.transfer(pair.server, pair.client, DOWN, WARM_UP)
            pair.transferBoth(TOTAL) { round -> if (round == 1) assertTrue(pair.initiateKeyUpdate(pair.server), "the server may update") }
            assertEquals(1, pair.keyUpdates(pair.client), "the client followed it")
            assertEquals(1, pair.keyUpdates(pair.server), "the server updated once")
            assertEquals("open", pair.closed(pair.client))
            assertEquals("open", pair.closed(pair.server))
        }

    @Test
    fun anUpdateWaitsForAnAcknowledgementOfTheCurrentKeyBeforeTheNextOne() =
        eachRecovery { pair ->
            pair.connected()
            pair.transfer(pair.client, pair.server, UP, WARM_UP)
            assertTrue(pair.initiateKeyUpdate(pair.client))
            assertFalse(pair.initiateKeyUpdate(pair.client), "the peer has not answered the first update")
            // One round trip: the update reaches the server, which answers with an acknowledgement under the new key.
            pair.streamSend(pair.client, LATE, "x", fin = false)
            pair.exchange(DEFAULT_PATH_LATENCY) { true }
            pair.streamSend(pair.client, LATE, "x", fin = false)
            pair.exchange(DEFAULT_PATH_LATENCY) { true }
            assertTrue(pair.initiateKeyUpdate(pair.client), "the new key was acknowledged, so a second update may start")
            pair.transferBoth(TOTAL / 4)
            assertEquals(2, pair.keyUpdates(pair.client))
            assertEquals(2, pair.keyUpdates(pair.server))
            assertEquals("open", pair.closed(pair.server))
        }

    @Test
    fun aPacketSealedWithTheOldKeyIsReadAfterTheUpdate() =
        eachRecovery { pair ->
            pair.connected()
            pair.transfer(pair.client, pair.server, UP, WARM_UP)
            // Sealed with the old key, held back by the network.
            pair.streamSend(pair.client, LATE, "sealed-with-the-old-key", fin = true)
            val old = pair.sends(pair.client)
            assertTrue(old.isNotEmpty())
            assertTrue(pair.initiateKeyUpdate(pair.client))
            pair.streamSend(pair.client, EARLY, "sealed-with-the-new-key", fin = true)
            val new = pair.sends(pair.client)
            assertTrue(new.isNotEmpty())
            pair.elapse(DEFAULT_PATH_LATENCY)
            // The server reads the new key's packets first, and so has updated when the old ones arrive.
            pair.deliver(new, pair.server)
            assertEquals(1, pair.keyUpdates(pair.server), "the new key's packet made the server update")
            pair.deliver(old, pair.server)
            assertEquals("sealed-with-the-new-key" to true, pair.readText(pair.server, EARLY))
            assertEquals("sealed-with-the-old-key" to true, pair.readText(pair.server, LATE))
            assertEquals("open", pair.closed(pair.server))
            pair.exchange(DEFAULT_PATH_LATENCY) { true }
            assertEquals("open", pair.closed(pair.client))
        }

    @Test
    fun aPacketSealedWithTheOldKeyIsReadByTheStarterAfterThePeerAnswered() =
        eachRecovery { pair ->
            pair.connected()
            pair.transfer(pair.client, pair.server, UP, WARM_UP)
            // The server's data sealed before it saw the update is still in flight when its answer is read.
            pair.streamSend(pair.server, SERVER_LATE, "server-old-key", fin = true)
            val old = pair.sends(pair.server)
            assertTrue(pair.initiateKeyUpdate(pair.client))
            pair.streamSend(pair.client, UP, "poke", fin = false)
            pair.elapse(DEFAULT_PATH_LATENCY)
            pair.deliver(pair.sends(pair.client), pair.server)
            pair.streamSend(pair.server, SERVER_EARLY, "server-new-key", fin = true)
            val new = pair.sends(pair.server)
            pair.elapse(DEFAULT_PATH_LATENCY)
            pair.deliver(new, pair.client)
            pair.deliver(old, pair.client)
            assertEquals("server-new-key" to true, pair.readText(pair.client, SERVER_EARLY))
            assertEquals("server-old-key" to true, pair.readText(pair.client, SERVER_LATE))
            assertEquals("open", pair.closed(pair.client))
        }

    @Test
    fun anUpdateBeforeTheHandshakeIsConfirmedIsRefused() =
        eachRecovery { pair ->
            pair.handshakeUpToTheClientsFinished()
            assertFalse(pair.confirmed(pair.client))
            assertFalse(pair.initiateKeyUpdate(pair.client), "RFC 9001 section 6.1: not before the handshake is confirmed")
            assertEquals(0, pair.keyUpdates(pair.client))
        }

    /** Both directions' bytes, by rounds, until each has [bytes]; [onRound] runs before each round's sends. */
    private fun QuichePairByHand.transferBoth(
        bytes: Int,
        onRound: (Int) -> Unit = {},
    ) {
        var sentUp = 0
        var sentDown = 0
        var gotUp = 0
        var gotDown = 0
        for (round in 0 until MAX_ROUNDS) {
            onRound(round)
            if (sentUp <
                bytes
            ) {
                sentUp +=
                    streamSend(client, UP, CHUNK.substring(0, minOf(CHUNK.length, bytes - sentUp)), fin = false).coerceAtLeast(0)
            }
            if (sentDown < bytes) {
                sentDown +=
                    streamSend(server, DOWN, CHUNK.substring(0, minOf(CHUNK.length, bytes - sentDown)), fin = false).coerceAtLeast(0)
            }
            exchange(DEFAULT_PATH_LATENCY) { true }
            gotUp += readAll(server, UP).first
            gotDown += readAll(client, DOWN).first
            if (gotUp == bytes && gotDown == bytes) return
        }
        error("after $MAX_ROUNDS rounds the server had read $gotUp of $bytes and the client $gotDown (sent $sentUp, $sentDown)")
    }

    private fun QuichePairByHand.transfer(
        from: QuicheConn,
        to: QuicheConn,
        stream: QuicStreamId,
        bytes: Int,
    ) {
        var sent = 0
        var got = 0
        for (round in 0 until MAX_ROUNDS) {
            if (sent <
                bytes
            ) {
                sent += streamSend(from, stream, CHUNK.substring(0, minOf(CHUNK.length, bytes - sent)), fin = false).coerceAtLeast(0)
            }
            exchange(DEFAULT_PATH_LATENCY) { true }
            got += readAll(to, stream).first
            if (got == bytes) return
        }
        error("after $MAX_ROUNDS rounds the peer had read $got of $bytes (sent $sent)")
    }

    private fun QuichePairByHand.connected() {
        handshakeUpToTheClientsFinished()
        exchange(DEFAULT_PATH_LATENCY) { true }
    }

    private fun eachRecovery(
        options: QuicClientOptions = migrationSimOptions(),
        run: suspend (QuichePairByHand) -> Unit,
    ) {
        for (congestion in listOf(CongestionControl.Bbr2, CongestionControl.Cubic())) {
            recordedTest {
                val pair = QuichePairByHand.open(simEnv(), options.withCongestionControl(congestion))
                try {
                    run(pair)
                } finally {
                    pair.close()
                }
            }
        }
    }

    private companion object {
        /** Client-initiated bidirectional streams are 0, 4, 8...; server-initiated unidirectional ones 3, 7. */
        val UP = QuicStreamId(0)
        val LATE = QuicStreamId(4)
        val EARLY = QuicStreamId(8)
        val DOWN = QuicStreamId(3)
        val SERVER_LATE = QuicStreamId(7)
        val SERVER_EARLY = QuicStreamId(11)
        const val WARM_UP = 64 * 1024
        const val TOTAL = 512 * 1024
        const val MAX_ROUNDS = 400
        val CHUNK = "k".repeat(64 * 1024)
    }
}
