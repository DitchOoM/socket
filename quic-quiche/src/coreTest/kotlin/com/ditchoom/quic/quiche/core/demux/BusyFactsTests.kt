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
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** What whoever runs the server is told of validation under load: busy began and ended, each Retry, each refusal for a share. */
@OptIn(InternalSocketApi::class)
class BusyFactsTests {
    /** The facts arrive on the observer's own path: each is awaited, never guessed at. */
    private suspend inline fun <reified T : Any> Channel<Observed>.next(crossinline wanted: (T) -> Boolean = { true }): T =
        withTimeout(10.seconds) {
            while (true) {
                val fact = receive()
                if (fact is T && wanted(fact)) return@withTimeout fact
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }

    @Test
    fun theObserverIsToldWhenBusyBeganAndEndedEachRetryAndEachRefusalByShare() =
        recordedBlocking {
            val seen = Channel<Observed>(Channel.UNLIMITED)
            val watch = TransportConfig.Default.observe(AllLayers.Debug, Observer { seen.trySend(it) }).watch
            val rig = BusyKit.rig(observe = watch)
            repeat(16) { n -> rig.io.arrive(BusyKit.initial(BusyKit.dcid(0x11, n)), host(n + 1)) }
            rig.pass()
            BusyKit.fill(rig, base = 100, count = 24)
            val one = host(500)
            hello(rig, one, seed = 1)
            val began = seen.next<ServerBusy>()
            assertEquals(BusyChange.Began, began.change)
            assertEquals(16L, began.load, "the load that made it busy: sixteen of sixty-four")
            assertEquals(StatelessAnswer.Retry, seen.next<StatelessReplied>().answer, "the Retry it was answered with")
            // Forty are taken: the share is kept from 48. The first eight of one address fill it, the ninth is refused for it, and told.
            repeat(9) { n ->
                hello(rig, one, seed = 10 + n)
                answer(rig, one)
            }
            assertEquals(1L, rig.counts.refusedByShare)
            seen.next<Dropped> { it.why == DropReason.AddressShareReached }
            // Everything ends: busy ends below an eighth.
            rig.conns.forEach { it.endWithLoop(ConnEnd.ServerClosed) }
            rig.pass()
            assertEquals(BusyChange.Ended, seen.next<ServerBusy>().change)
            assertEquals(1L, rig.counts.busyBegan)
            assertEquals(1L, rig.counts.busyEnded)
        }
}
