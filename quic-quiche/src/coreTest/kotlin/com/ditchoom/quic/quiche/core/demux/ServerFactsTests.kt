@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.buffer.bytes
import com.ditchoom.quic.AcceptRefusal
import com.ditchoom.quic.AcceptRefused
import com.ditchoom.quic.EndedConnectionLetGo
import com.ditchoom.quic.Quic
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.demux.ServerRig.Companion.initial
import com.ditchoom.quic.quiche.core.demux.ServerRig.Companion.peer
import com.ditchoom.quic.quiche.core.observe.ServerCounts
import com.ditchoom.quic.quiche.core.observe.ServerFacts
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.PassCounter
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What a server tells of the Initials it does not turn into connections: each refusal with its reason, and no address. */
@OptIn(InternalSocketApi::class)
class ServerFactsTests {
    /** quiche that answers NULL to every accept, as it does for transport parameters it cannot encode. */
    private class RefusingAccept(
        private val inner: QuicheApi,
    ) : QuicheApi by inner {
        override fun accept(
            scidAddr: Long,
            scidLen: Int,
            odcidAddr: Long,
            odcidLen: Int,
            localAddr: Long,
            localAddrLen: Int,
            peerAddr: Long,
            peerAddrLen: Int,
            config: com.ditchoom.quic.quiche.QuicheConfig,
        ) = com.ditchoom.quic.quiche.QuicheAccept.Refused
    }

    private fun watching(): Pair<Channel<Observed>, Watch> {
        val seen = Channel<Observed>(Channel.UNLIMITED)
        val watch = TransportConfig.Default.observe(AllLayers.Debug, Observer { seen.trySend(it) }).watch
        return seen to watch
    }

    @Test
    fun aServerAcceptRefusedBecauseQuicheCouldNotBuildTheConnectionSaysSoAndWhichPeer() {
        val (seen, watch) = watching()
        val rig = ServerRig(RefusingAccept(StubQuicheApi()), observe = watch)
        rig.io.arrive(initial(Random(1).nextBytes(8)), peer(1))
        rig.pass(0)
        recordedBlocking {
            val refused = withTimeout(10.seconds) { seen.receive() }
            assertIs<AcceptRefused>(refused)
            assertEquals(AcceptRefusal.QuicheDeclined, refused.why)
            assertTrue(Quic.covers(refused), "it is a QUIC fact")
            val text = refused.toString()
            assertFalse(peer(1).hi.toString() in text && peer(1).hi != 0L, "no address in $text")
            println("ACCEPT REFUSED: $text")
        }
    }

    @Test
    fun anEndedConnectionThatIsLetGoWithWhatNobodyReadIsCountedAndTold() {
        val (seen, watch) = watching()
        val counts = ServerCounts(ServerFacts.of(watch, Where.Server(1), PassCounter()))
        counts.endedUnkept(300L)
        assertEquals(1L, counts.endedNotKept)
        recordedBlocking {
            val told = withTimeout(10.seconds) { seen.receive() }
            assertEquals(300.bytes, assertIs<EndedConnectionLetGo>(told).unread)
            assertTrue(Quic.covers(told), "it is a QUIC fact")
        }
    }
}
