package com.ditchoom.socket.quic.core.demux

import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.StubQuicheApi
import com.ditchoom.socket.quic.core.conn.CallerPlace
import com.ditchoom.socket.quic.core.demux.ServerRig.Companion.initial
import com.ditchoom.socket.quic.core.demux.ServerRig.Companion.peer
import com.ditchoom.socket.quic.core.demux.ServerRig.Companion.short
import com.ditchoom.socket.quic.core.edge.CloseWork
import com.ditchoom.socket.quic.core.observe.LoopEnd
import com.ditchoom.socket.testkit.flight.recordedBlocking
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * A server connection offered at its client's 0-RTT runs its handler before its handshake completes, so the handshake
 * can complete in the very serve that ends it; a completion asks the loop for spare ids, which has the loop enter the
 * ended connection. However such a connection stops existing it is freed once, and a `close()` of it waits on that.
 */
class DemuxEarlyReleaseTests {
    @Test
    fun aConnectionWhoseHandshakeCompletesInTheServeItsServersCloseWentOutInIsFreed() =
        recordedBlocking {
            val (api, rig) = offeredEarly(seed = 21)
            api.established = true
            rig.demux.beginShutdown()
            rig.pass(1)
            assertEquals(ServerPhase.Stopped, rig.demux.phase())
            assertFreed(rig, "its handshake completed in the serve its server's close went out in")
        }

    @Test
    fun aConnectionWhosePeerClosedAsItsHandshakeCompletedIsFreedWhenItsLoopStops() =
        recordedBlocking {
            val (api, rig) = offeredEarly(seed = 22)
            api.established = true
            api.peerError = QuicError.NoError
            rig.arriveFor(0)
            rig.pass(1)
            rig.loop.stopHere(LoopEnd.Closed)
            assertFreed(rig, "its peer closed as its handshake completed, and its loop stopped")
        }

    @Test
    fun aConnectionItsHandlerClosedAsItsHandshakeCompletedIsFreedWhenItsLoopStops() =
        recordedBlocking {
            val (api, rig) = offeredEarly(seed = 23)
            api.established = true
            rig.conns.single().submit(CloseWork(QuicError.NoError), CallerPlace.HandToLoop)
            rig.pass(1)
            rig.loop.stopHere(LoopEnd.Closed)
            assertFreed(rig, "its handler closed it as its handshake completed, and its loop stopped")
        }

    @Test
    fun aConnectionClosedBeforeItsHandshakeCompletedIsFreedWhenItsServerCloses() =
        recordedBlocking {
            val (_, rig) = offeredEarly(seed = 24)
            rig.demux.beginShutdown()
            rig.pass(1)
            rig.pass(2)
            assertEquals(ServerPhase.Stopped, rig.demux.phase())
            assertFreed(rig, "its server closed before its handshake completed")
        }

    @Test
    fun aConnectionWhosePeerWentAwayBeforeItsHandshakeCompletedIsFreedWhenItsLoopStops() =
        recordedBlocking {
            val (api, rig) = offeredEarly(seed = 25)
            api.peerError = QuicError.NoError
            rig.arriveFor(0)
            rig.pass(1)
            rig.loop.stopHere(LoopEnd.Closed)
            assertFreed(rig, "its peer went away before its handshake completed, and its loop stopped")
        }

    @Test
    fun aConnectionWhoseHandshakeCompletedThenEndedIsFreed() =
        recordedBlocking {
            val (api, rig) = offeredEarly(seed = 26)
            api.established = true
            rig.arriveFor(0)
            rig.pass(1)
            api.peerError = QuicError.NoError
            rig.arriveFor(0)
            rig.pass(2)
            rig.loop.stopHere(LoopEnd.Closed)
            assertFreed(rig, "its handshake completed and its peer closed it later")
        }

    /**
     * A server whose one connection was accepted and has not completed its handshake; a CONNECTION_CLOSE lingers for
     * quiche's drain, and the completed handshake wants spare ids.
     */
    private fun offeredEarly(seed: Int): Pair<StubQuicheApi, ServerRig> {
        val api =
            StubQuicheApi().apply {
                established = false
                emitOneDatagramOnClose = true
                scidsLeft = SPARE_IDS
                connTimeout = 3.seconds
            }
        val rig = ServerRig(api)
        rig.io.arrive(initial(Random(seed).nextBytes(8)), peer(1))
        rig.pass(0)
        return api to rig
    }

    /** A datagram for the [n]th accepted connection arrives: the loop enters it in the next pass. */
    private fun ServerRig.arriveFor(n: Int) = io.arrive(short(accepted[n].scid0, accepted[n].scid1), peer(n + 1))

    private fun assertFreed(
        rig: ServerRig,
        situation: String,
    ) {
        assertEquals(
            1,
            rig.sinks.single().releases,
            "close() of an early-offered connection did not return after $situation: freed never completed",
        )
    }

    private companion object {
        const val SPARE_IDS = 2L
    }
}
