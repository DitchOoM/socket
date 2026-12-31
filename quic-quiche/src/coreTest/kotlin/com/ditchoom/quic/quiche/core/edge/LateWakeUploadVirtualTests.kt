package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Deadline
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.time.ClockBase
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.read
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.tuning.CongestionControl
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.testkit.search.SearchBreadth
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * How much of a link an upload fills when the sender's timed waits end late, as a phone's do: they count whole milliseconds and wake a
 * sleeping core. All in virtual time over a link of a known rate, so the numbers are the same on every machine. The link carries little
 * for its first half second, which ends BBR's startup early, and then opens: from there on only its probes can find the rate, and a sender
 * that loses the lateness of every wake probes no faster than it already sends. It stayed at 0.34 MB/s on a 5 MB/s link.
 */
class LateWakeUploadVirtualTests {
    @Test
    fun aSenderWhoseTimersWakeLateFillsALinkThatOpened() {
        for (roundTrip in ROUND_TRIPS.of(listOf(8.milliseconds, 20.milliseconds))) {
            val onTime = share(CongestionControl.Bbr2, roundTrip, late = ZERO)
            for (late in listOf(500.microseconds, 1200.microseconds, 5.milliseconds)) {
                val share = share(CongestionControl.Bbr2, roundTrip, late)
                val told = "timers $late late, $roundTrip round trip: ${percent(share)} of the link; on time ${percent(onTime)}"
                assertTrue(share >= FILLS, told)
            }
        }
    }

    /** What the test above holds the late sender to is what the same upload reaches with exact timers, or with CUBIC, which quiche does not pace. */
    @Test
    fun theSameUploadFillsTheLinkWithExactTimersAndWithoutPacing() {
        for (roundTrip in ROUND_TRIPS.of(listOf(8.milliseconds, 20.milliseconds))) {
            val exact = share(CongestionControl.Bbr2, roundTrip, late = ZERO)
            assertTrue(exact >= FILLS, "exact timers, $roundTrip round trip: ${percent(exact)}")
            val unpaced = share(CongestionControl.Cubic(), roundTrip, late = 1200.microseconds)
            assertTrue(unpaced >= FILLS, "CUBIC, $roundTrip round trip: ${percent(unpaced)}")
        }
    }

    /**
     * A sender held for two seconds, as by a garbage collection or by a phone that put its app to sleep, is not owed what it missed: it
     * comes back with an initial window at most beside what its rate gives, and not with its whole free window in one millisecond.
     */
    @Test
    fun aSenderHeldForSecondsComesBackWithAShortBurst() {
        VirtualPair.with(options(CongestionControl.Bbr2, HELD_TOTAL), oneWay = 10.milliseconds, base = ClockBase.Libquiche) { pair ->
            pair.link.bytesPerSecond(End.Server, FAST)
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            var got = 0L
            val serving = launch { server.acceptEachStream { (this as QuicStream).countInto(HELD_TOTAL) { got += it } } }
            val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
            val writing = launch { stream.send.seam.writeAndFree(payload(HELD_TOTAL), SendEnd.Finish, Deadline.Within(5.minutes)) }
            pair.runUntil(within = 5.minutes) { got >= HELD_TOTAL / 4 }
            val before = pair.now()
            pair.runFor(100.milliseconds)
            val inTenMillis = pair.sentBy(End.Client, before).size / 10
            assertTrue(inTenMillis >= FAST / 100 / 1500 * FILLS, "the link was not full before: $inTenMillis datagrams in 10 ms")
            pair.stall(2.seconds)
            val back = pair.now()
            pair.runFor(1.milliseconds)
            val first = pair.sentBy(End.Client, back).size
            // The initial window (RFC 9002, 7.7), then the millisecond's own and the one the loop sends ahead, both at the 1.25 times
            // its rate BBR probes with.
            val most = INITIAL_WINDOW + inTenMillis * 2 / 10 * 5 / 4
            assertTrue(first <= most, "$first datagrams in the first millisecond back, at most $most; $inTenMillis in 10 ms before")
            writing.cancel()
            serving.cancel()
        }
    }

    /**
     * The upload began on a jumbo link and moved to one of 1500-byte frames, which loses each probe of 8972 bytes. The search ends with
     * a lost probe and leaves the size as it was: the pacer that went on counting in datagrams of 8972 made up for no late wake.
     */
    @Test
    fun aSenderThatLeftAJumboLinkStillMakesUpForLateTimers() {
        val probing = options(CongestionControl.Bbr2, HELD_TOTAL).sizedBy(DatagramSize.Probed)
        VirtualPair.with(probing, oneWay = 10.milliseconds, ceiling = PathCeiling.Known(JUMBO), base = ClockBase.Libquiche) { pair ->
            pair.clientTimersLate = 1200.microseconds
            pair.link.bytesPerSecond(End.Server, FAST)
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            var got = 0L
            val serving = launch { server.acceptEachStream { (this as QuicStream).countInto(HELD_TOTAL) { got += it } } }
            val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
            val writing = launch { stream.send.seam.writeAndFree(payload(HELD_TOTAL), SendEnd.Finish, Deadline.Within(5.minutes)) }
            pair.runUntil(within = 10.seconds) { pair.clientFirstPath().pmtu == JUMBO.toLong() }
            pair.client.parts.migrate(PeerKey.v4(0, 0L), RttPrior.CONFIGURED, pair.freshNetwork())
            pair.carries = ETHERNET
            pair.link.bytesPerSecond(End.Server, SLOW)
            val moved = pair.now()
            pair.runFor(SEARCH_FOR)
            val probes = pair.sentBy(End.Client, moved).count { it.bytes.size == JUMBO }
            assertTrue(probes >= 3, "the new path's search asked for $JUMBO bytes: $probes probes")
            pair.link.bytesPerSecond(End.Server, FAST)
            pair.runFor(1.seconds)
            val before = got
            pair.runFor(1.seconds)
            val share = (got - before) / FAST.toDouble()
            assertTrue(share >= FILLS, "${percent(share)} of the link in the second second after it opened")
            writing.cancel()
            serving.cancel()
        }
    }

    /** The part of what the link could carry from the upload's start to its last byte that the upload was. */
    private fun share(
        congestion: CongestionControl,
        roundTrip: Duration,
        late: Duration,
    ): Double {
        var share = 0.0
        VirtualPair.with(options(congestion), oneWay = roundTrip / 2, base = ClockBase.Libquiche) { pair ->
            pair.link.bytesPerSecond(End.Server, SLOW)
            pair.clientTimersLate = late
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            var got = 0L
            val serving = launch { server.acceptEachStream { (this as QuicStream).countInto(TOTAL) { got += it } } }
            val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
            val began = pair.now()
            launch { stream.send.seam.writeAndFree(payload(), SendEnd.Finish, Deadline.Within(5.minutes)) }
            pair.runFor(SLOW_FOR)
            pair.link.bytesPerSecond(End.Server, FAST)
            pair.runUntil(within = 5.minutes) { got >= TOTAL }
            assertEquals(TOTAL.toLong(), got)
            val slow = SLOW_FOR.inWholeMilliseconds / 1e3
            share = TOTAL / (slow * SLOW + ((pair.now() - began) / 1e9 - slow) * FAST)
            serving.cancel()
        }
        return share
    }

    private suspend fun QuicStream.countInto(
        total: Int,
        got: (Int) -> Unit,
    ) {
        var left = total
        while (left > 0) {
            receive.seam.read(Deadline.Within(5.minutes)) {
                left -= it.remaining()
                got(it.remaining())
                it.position(it.limit())
            }
        }
    }

    private fun options(
        congestion: CongestionControl,
        window: Int,
    ) = options(congestion).withFlowControl(
        FlowControl.Default.withInitialMaxData(window.bytes).withInitialMaxStreamDataBidiRemote(window.bytes),
    )

    private fun options(congestion: CongestionControl) =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(10.minutes) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())
            .withCongestionControl(congestion)

    private fun payload(bytes: Int = TOTAL): ReadBuffer {
        val out = BufferPool.io.allocate(bytes.bytes)
        out.position(bytes)
        out.resetForRead()
        return out
    }

    private fun percent(share: Double) = "${(share * 100).toInt()} %"

    private companion object {
        /** The two round trips of the uploads: the first on a slow host. */
        val ROUND_TRIPS = SearchBreadth.of(onDesktop = 2, onSlowHost = 1)

        const val TOTAL = 5_000_000
        const val HELD_TOTAL = 16_000_000

        /** Datagrams in the initial window RFC 9002 bounds a burst with. */
        const val INITIAL_WINDOW = 10
        const val SLOW = 400_000L
        const val FAST = 5_000_000L
        val SLOW_FOR = 500.milliseconds

        /** The payload of a frame of 9000 bytes and of one of 1500, over IPv4. */
        const val JUMBO = 8972
        const val ETHERNET = 1472

        /** Four round trips of the search, each behind what the slow link queued. */
        val SEARCH_FOR = 3.seconds

        /** The late sender's share is 7 to 11 % where the lateness is lost and over 80 % and more where it is made up. */
        const val FILLS = 0.7
    }
}
