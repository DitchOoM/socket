@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp.internal.seat.tape

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Every tape of every operating system, played into the seat: the calls the seat makes on its channel are the ones the tape holds,
 * in its order, with the same bytes; the poller's turns come where the tape had them; and the app above the seat sees what it saw.
 * The tapes of the other system play here too: what macOS did and what Linux did are both things the seat must handle on any host.
 * No socket is read or written, and nothing waits.
 */
class SeatTapeReplayTests {
    private fun play(platform: String) {
        for (scenario in SeatScenarios.all) {
            val tape = SeatTapes.load(platform, scenario)
            scenario.needs(tape)?.let { error("the $platform tape of ${scenario.name} is not that scenario: $it") }
            val result = ReplayRun.run(tape, scenario)
            assertTrue(result.clean, "$platform ${scenario.name}: ${result.problems}")
        }
    }

    @Test
    fun theTapesRecordedOnMacosPlay() = play("macos")

    @Test
    fun theTapesRecordedOnLinuxPlay() = play("linux")
}
