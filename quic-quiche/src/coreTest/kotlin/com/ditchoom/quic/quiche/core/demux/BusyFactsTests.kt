@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.quic.BusyChange
import com.ditchoom.quic.DropReason
import com.ditchoom.quic.Dropped
import com.ditchoom.quic.ServerBusy
import com.ditchoom.quic.StatelessAnswer
import com.ditchoom.quic.StatelessReplied
import com.ditchoom.quic.quiche.core.demux.BusyKit.answer
import com.ditchoom.quic.quiche.core.demux.BusyKit.hello
import com.ditchoom.quic.quiche.core.demux.BusyKit.host
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlin.test.Test
import kotlin.test.assertEquals

/** What whoever runs the server is told of validation under load: busy began and ended, each Retry, each refusal for a share. */
@OptIn(InternalSocketApi::class)
class BusyFactsTests {
    @Test
    fun theObserverIsToldWhenBusyBeganAndEndedEachRetryAndEachRefusalByShare() {
        val seen = ArrayList<Observed>()
        val watch = TransportConfig.Default.observe(AllLayers.Debug, Observer { seen += it }).watch
        val rig = BusyKit.rig(observe = watch)
        repeat(16) { n -> rig.io.arrive(BusyKit.initial(BusyKit.dcid(0x11, n)), host(n + 1)) }
        rig.pass()
        val one = host(500)
        hello(rig, one, seed = 1)
        val began = seen.filterIsInstance<ServerBusy>()
        assertEquals(listOf(BusyChange.Began), began.map { it.change })
        assertEquals(16L, began.single().load, "the load that made it busy: sixteen of sixty-four")
        assertEquals(1, seen.filterIsInstance<StatelessReplied>().count { it.answer == StatelessAnswer.Retry })
        // Nine addresses' worth from one: the share is eight, the ninth is refused and told.
        repeat(9) { n ->
            hello(rig, one, seed = 10 + n)
            answer(rig, one)
        }
        assertEquals(1L, rig.counts.refusedByShare, "the ninth Initial of one address is refused: ${rig.accepted.count { it.peer == one }} held, ${seen.map { it::class.simpleName }}")
        val refused = seen.filterIsInstance<Dropped>().filter { it.why == DropReason.AddressShareReached }
        assertEquals(1, refused.size, "the ninth Initial of one address is refused for its share, and told")
        assertEquals(1L, rig.counts.refusedByShare)
        // Everything ends: busy ends below an eighth.
        rig.conns.forEach { it.endWithLoop(ConnEnd.ServerClosed) }
        rig.pass()
        assertEquals(listOf(BusyChange.Began, BusyChange.Ended), seen.filterIsInstance<ServerBusy>().map { it.change })
        assertEquals(1L, rig.counts.busyBegan)
        assertEquals(1L, rig.counts.busyEnded)
    }
}
