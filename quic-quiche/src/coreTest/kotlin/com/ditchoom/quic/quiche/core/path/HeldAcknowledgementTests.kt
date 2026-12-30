package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Span
import com.ditchoom.quic.quiche.PeerMigrationPermission
import com.ditchoom.quic.quiche.core.testing.AS_MEANT
import com.ditchoom.quic.quiche.core.time.WakeSink
import com.ditchoom.quic.quiche.core.time.WakeState
import kotlin.test.Test
import kotlin.test.assertEquals

/** A peer that said how long it may hold an acknowledgement is not silent for as long, and is after it. */
class HeldAcknowledgementTests {
    private class Facts(
        private val ackDelay: Span,
    ) : PathFacts by ClientMachineTests.Rig() {
        override fun activeProbes() = ActiveProbes(0L)

        override fun activeRttNanos() = 20 * MS

        override fun peerTerms() = PeerTerms(PeerMigrationPermission.Permitted, ackDelay)
    }

    /** When a client that sent once is told that nobody answers, woken only when it asks to be. */
    private fun silentAfter(ackDelay: Long): Long {
        val watch = PathSilence(Facts(Span(ackDelay)), SilenceRule(Silence.On, Span(60 * SECOND), PathNewsCell(), AS_MEANT))
        watch.baseline()
        val sent = SECOND
        var now = sent
        watch.handed(Nanos(now), data = 1, pings = 0)
        while (now < 60 * SECOND) {
            watch.verdict(Nanos(now))
            watch.unreached(Nanos(now), Acks.OfThePath)
            if (watch.now() is PathNews.Silent) return now - sent
            val sink = WakeSink()
            watch.offerWake(sink, readers = 0)
            check(sink.state() == WakeState.Asked) { "no wake is asked for" }
            now = maxOf(now + 1, sink.earliest().value)
        }
        error("never silent")
    }

    @Test
    fun aPeerIsNotSilentForAsLongAsItMayHoldItsAcknowledgement() {
        assertEquals(10 * SECOND + SilenceThreshold.LATE_FLOOR.nanos, silentAfter(10 * SECOND))
        assertEquals(16_383 * MS + SilenceThreshold.LATE_FLOOR.nanos, silentAfter(16_383 * MS))
    }

    /** What every usual peer says changes nothing. */
    @Test
    fun aUsualPeerIsSilentAfterThePatience() {
        assertEquals(SilenceThreshold.SHIPPED.patience.nanos, silentAfter(25 * MS))
        assertEquals(SilenceThreshold.SHIPPED.patience.nanos, silentAfter(1_500 * MS))
    }

    private companion object {
        const val MS = 1_000_000L
        const val SECOND = 1_000 * MS
    }
}
