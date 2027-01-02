package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.quic.QuicCloseLinger
import com.ditchoom.quic.QuicUnfinished
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.udp.BatchSent
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ShutdownReport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/** What a listener's close says it left: nothing, or the datagrams its socket would not take until the close's limit. */
@OptIn(ExperimentalSansIoApi::class)
class ListenerCloseReportTests {
    /** A socket that takes nothing once [full]. */
    private class Filling(
        private val real: EndpointLinks,
    ) : EndpointLinks by real {
        @Volatile var full = false

        override fun send(batch: SendBatch): BatchSent =
            if (full) BatchSent.UpTo(0, DatagramRefusal.NotNow.WouldBlock) else real.send(batch)
    }

    private val linger = assertIs<QuicCloseLinger.UntilPeerDone.Made.Ok>(QuicCloseLinger.UntilPeerDone.of(100.milliseconds)).linger
    private val options = coreTestOptions.withCloseLinger(linger)

    private fun closed(full: Boolean): ShutdownReport =
        recordedBlocking {
            var report: ShutdownReport = ShutdownReport.Clean.Confirmed
            var io: Filling? = null
            val arrived = CompletableDeferred<Unit>()
            val serving = { real: EndpointLinks -> Filling(real).also { io = it } }
            withCoreServer(realClock, options = options.forServer(), wrapIo = serving, onConnection = {
                arrived.complete(Unit)
                awaitCancellation()
            }) { server ->
                connectCore(realClock, server.port, loops = realClock.loops)
                arrived.await()
                io?.full = full
                report = CoreListener(server, Serves.Confirmed).closeAll()
            }
            report
        }

    @Test
    fun aListenerWhoseSocketTakesNothingSaysWhatItCouldNotSend() {
        val left = assertIs<QuicUnfinished>(assertIs<ShutdownReport.Incomplete>(closed(full = true)).unfinished.single())
        assertEquals(UnfinishedWhy.LimitReached, left.why)
        assertTrue(left.datagramsNotSent > 0, "$left")
        assertTrue(left.streams.isEmpty())
    }

    @Test
    fun aListenerWhoseSocketTakesEverythingClosesClean() = assertSame(ShutdownReport.Clean.Confirmed, closed(full = false))
}
