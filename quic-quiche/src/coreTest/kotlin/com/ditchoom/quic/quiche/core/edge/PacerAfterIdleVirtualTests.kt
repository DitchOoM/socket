package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.writeFully
import com.ditchoom.quic.quiche.OwnedHalfCloseable
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.core.time.ClockBase
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.tuning.CongestionControl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Upstream quiche commit 21ef07c resets the pacer's burst tokens after an idle period under BBRv2, which is this library's default
 * congestion control. The case it is about: a sender that has just moved 1 MB sits idle for ten seconds and then sends 100 KB, over a
 * 20 ms round trip and a 40 Mbit link, on the virtual clock with quiche's own send times obeyed. The time from the first byte of the
 * 100 KB to the server's last is printed (`[pacer-idle]`) for BBR2 and for CUBIC, after ten idle seconds and right after the warm-up.
 */
class PacerAfterIdleVirtualTests {
    @Test
    fun cubicNotIdle() = println("[pacer-idle] CUBIC not idle ${millis(upload(CongestionControl.Cubic(), Duration.ZERO))} ms")

    @Test
    fun cubicIdleTenSeconds() = println("[pacer-idle] CUBIC idle 10 s ${millis(upload(CongestionControl.Cubic(), IDLE))} ms")

    @Test
    fun bbr2NotIdle() = println("[pacer-idle] BBR2 not idle ${millis(upload(CongestionControl.Bbr2, Duration.ZERO))} ms")

    @Test
    fun aBbr2SenderIdleForTenSecondsSendsAHundredKilobytesAsFastAsOneThatWasNot() {
        val after = upload(CongestionControl.Bbr2, IDLE)
        val straightAway = upload(CongestionControl.Bbr2, Duration.ZERO)
        println("[pacer-idle] 100 KB after 1 MB: BBR2 idle ${millis(after)} ms, BBR2 not idle ${millis(straightAway)} ms")
        assertTrue(
            after <= straightAway + 2 * ROUND_TRIP.inWholeNanoseconds,
            "BBR2 after ten idle seconds took ${millis(after)} ms, not idle ${millis(straightAway)} ms",
        )
    }

    /** Nanoseconds from the first byte of [SECOND] written, [idle] after the warm-up arrived whole, to the last byte read. */
    private fun upload(
        congestion: CongestionControl,
        idle: Duration,
    ): Long {
        var took = -1L
        VirtualPair.with(
            scenarioOptions.withCongestionControl(congestion),
            oneWay = ROUND_TRIP / 2,
            base = ClockBase.Libquiche,
        ) { pair ->
            pair.link.bytesPerSecond(End.Server, LINK)
            var warmGot = 0
            var secondGot = 0
            val serving =
                launch {
                    val server = pair.accept()
                    val warm = server.acceptStream()
                    while (warmGot < WARM) warmGot += (warm.read(1.hours, ::drain) as ScopedReadResult.Data).value
                    val second = server.acceptStream()
                    while (secondGot < SECOND) secondGot += (second.read(1.hours, ::drain) as ScopedReadResult.Data).value
                }
            val warming = launch { send(pair, WARM) }
            pair.runUntil(within = 60.seconds) { warmGot >= WARM }
            // What the warm-up still had in flight arrives first, a step at a time, as the pass allowance counts sent datagrams.
            pair.settleFor(100.milliseconds)
            pair.runFor(idle + 1.milliseconds)
            val from = pair.now()
            val second = launch { send(pair, SECOND) }
            pair.runUntil(within = 60.seconds) { secondGot >= SECOND }
            took = pair.now() - from
            warming.cancel()
            second.cancel()
            serving.cancel()
        }
        return took
    }

    private fun drain(buffer: com.ditchoom.buffer.ReadBuffer): Int {
        val n = buffer.remaining()
        buffer.position(buffer.limit())
        return n
    }

    private suspend fun CoroutineScope.send(
        pair: VirtualPair,
        size: Int,
    ) {
        val out = BufferPool.io.allocate(size.bytes)
        try {
            repeat(size) { out.writeByte(it.toByte()) }
            out.resetForRead()
            val stream = pair.client.connection.openStream()
            stream.writeFully(out, 1.hours)
            (stream as OwnedHalfCloseable).finishWriting()
        } finally {
            out.freeIfNeeded()
        }
    }

    private companion object {
        val IDLE = 10.seconds
        val ROUND_TRIP = 20.milliseconds
        const val WARM = 1_000_000
        const val SECOND = 100_000

        /** 40 Mbit a second. */
        const val LINK = 5_000_000L
    }
}
