@file:OptIn(com.ditchoom.io.InternalIoApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.ditchoom.http.tunnel

import com.ditchoom.http.tunnel.testkit.ClientReset
import com.ditchoom.http.tunnel.testkit.Http2Peer
import com.ditchoom.http.tunnel.testkit.Http2TunnelRigs
import com.ditchoom.http.tunnel.testkit.RigScope
import com.ditchoom.io.readEach
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossKind
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A graceful close is bounded: our finish goes out and the call returns; the peer's end is waited for at most the goodbye (the stream's
 * write policy, five seconds at most), and a peer that never ends its direction has the stream reset (RST_STREAM CANCEL, RFC 9113
 * section 6.4) and the reads end `End.Lost(LossKind.EndUnconfirmed)`. Virtual time: nothing here sleeps.
 */
class Http2GoodbyeTests {
    @Test
    fun aPeerThatNeverAnswersOurFinishIsResetWhenTheGoodbyeBoundPasses() =
        runTest {
            val rigs = Http2TunnelRigs(where = RigScope.In(backgroundScope))
            val rig = rigs.create()
            val opening = async { rig.opener.open(rig.request) }
            rig.peer.accept()
            val stream = assertIs<TunnelOpen.Opened>(opening.await()).stream
            val reading = async { stream.readEach { } }

            stream.close()
            runCurrent()
            val peer = rig.peer as Http2Peer
            assertEquals(ClientReset.None, peer.clientReset(), "the stream was reset before the goodbye bound")

            advanceTimeBy(GOODBYE_LIMIT - 1.milliseconds)
            runCurrent()
            assertEquals(ClientReset.None, peer.clientReset(), "the stream was reset before the goodbye bound")
            assertFalse(reading.isCompleted, "the reads ended before the goodbye bound")

            advanceTimeBy(2.milliseconds)
            runCurrent()
            val seen = assertIs<ClientReset.Seen>(peer.clientReset(), "the peer never answered and the stream was not reset")
            assertEquals(8L, seen.code, "RST_STREAM(CANCEL)")
            val end = assertIs<End.Lost>(reading.await())
            assertEquals(LossKind.EndUnconfirmed, end.kind)
        }

    @Test
    fun aPeerThatEndsItsDirectionWithinTheBoundIsNotReset() =
        runTest {
            val rigs = Http2TunnelRigs(where = RigScope.In(backgroundScope))
            val rig = rigs.create()
            val opening = async { rig.opener.open(rig.request) }
            val server = rig.peer.accept()
            val stream = assertIs<TunnelOpen.Opened>(opening.await()).stream
            val reading = async { stream.readEach { } }

            stream.close()
            runCurrent()
            advanceTimeBy(1.seconds)
            server.closeWrite()
            runCurrent()
            assertTrue(reading.await() === End.PeerFinished)
            advanceTimeBy(GOODBYE_LIMIT * 2)
            runCurrent()
            assertEquals(ClientReset.None, (rig.peer as Http2Peer).clientReset(), "a stream the peer ended in time was reset")
        }
}
