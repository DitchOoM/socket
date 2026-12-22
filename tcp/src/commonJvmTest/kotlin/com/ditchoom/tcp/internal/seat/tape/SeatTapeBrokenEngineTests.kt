@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp.internal.seat.tape

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.tcp.internal.seat.SeatChannel
import com.ditchoom.transport.TransportException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Engines that each get one thing wrong, played against every tape: a tape fails exactly when it holds the behaviour the engine gets
 * wrong, so a tape is a check of that behaviour and of nothing else. [Broken] sits between the seat and the tape and changes what the
 * seat is told, the way an engine that read the operating system's answer wrongly would.
 */
class SeatTapeBrokenEngineTests {
    private class Broken(
        private val inner: SeatChannel,
        private val way: Way,
    ) : SeatChannel by inner {
        override fun read(into: PlatformBuffer): Int {
            val n =
                try {
                    inner.read(into)
                } catch (e: TransportException) {
                    // A reset reported as the end of the stream: what an engine that treats ECONNRESET as EOF does.
                    if (way == Way.ResetAsEnd && TapeFault.of(e) == TapeFault.ConnectionReset) return -1
                    throw e
                }
            return when {
                way == Way.WouldBlockAsEnd && n == 0 -> -1
                way == Way.EndAsWouldBlock && n == -1 -> 0
                else -> n
            }
        }

        override fun write(
            sources: Array<ReadBuffer?>,
            count: Int,
        ): Long {
            val offered = SourceBytes.of(sources, count).size.toLong()
            val taken = inner.write(sources, count)
            // A partial write counted as whole: what an engine that does not look at the count does.
            return if (way == Way.PartialAsWhole && taken in 1 until offered) offered else taken
        }

        override fun abortNow() {
            if (way == Way.AbortAsClose) inner.closeNow() else inner.abortNow()
        }
    }

    private enum class Way { PartialAsWhole, WouldBlockAsEnd, EndAsWouldBlock, ResetAsEnd, AbortAsClose }

    /** The tapes that hold what each way gets wrong. */
    private fun holds(
        way: Way,
        tape: SeatTape,
    ): Boolean =
        when (way) {
            Way.PartialAsWhole -> tape.seat.any { it is SeatStep.Write && it.accepted.isNotEmpty() && it.accepted.size < it.requested }
            Way.WouldBlockAsEnd -> tape.seat.any { it === SeatStep.ReadNothing }
            Way.EndAsWouldBlock -> tape.seat.any { it === SeatStep.ReadEnd }
            Way.ResetAsEnd -> tape.seat.any { it is SeatStep.ReadFailed && it.fault == TapeFault.ConnectionReset }
            Way.AbortAsClose -> tape.seat.any { it === SeatStep.AbortNow }
        }

    private fun check(way: Way) {
        var failed = 0
        for (platform in SeatTapes.platforms) {
            for (scenario in SeatScenarios.all) {
                val tape = SeatTapes.load(platform, scenario)
                val result = ReplayRun.run(tape, scenario) { Broken(it, way) }
                val expected = holds(way, tape)
                assertEquals(expected, !result.clean, "$way against the $platform tape of ${scenario.name}: ${result.problems}")
                if (!result.clean) failed++
            }
        }
        assertTrue(failed > 0, "$way fails no tape: nothing checks what it gets wrong")
    }

    @Test
    fun anEngineThatCountsAPartialWriteAsWholeFailsOnlyThePartialWriteTapes() = check(Way.PartialAsWhole)

    @Test
    fun anEngineThatTakesAWouldBlockForTheEndFailsOnlyTheTapesWithAWouldBlock() = check(Way.WouldBlockAsEnd)

    @Test
    fun anEngineThatTakesTheEndForAWouldBlockFailsOnlyTheTapesThatEnd() = check(Way.EndAsWouldBlock)

    @Test
    fun anEngineThatTakesAResetForTheEndFailsOnlyTheTapesThatReset() = check(Way.ResetAsEnd)

    @Test
    fun anEngineThatClosesWhereItShouldResetFailsOnlyTheTapeThatResets() = check(Way.AbortAsClose)
}
