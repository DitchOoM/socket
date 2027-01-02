package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.IdleTimeout
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A phone's carrying socket holds what it is given while the radio carries nothing, and takes more once the radio moves it again. For a silent
 * connection that is a sign as good as a word of the system's: the path under test is asked in that moment.
 */
class RoomAgainTests {
    /**
     * Nothing gets through and the carrying socket, full, takes nothing, until the system moves datagrams again. The path under test is asked in that
     * moment and not when its pace, 18 s by then, says so. The old port stays dead, so only the new one can answer.
     */
    @Test
    fun aFullSocketThatTakesDatagramsAgainHasThePathUnderTestAskedAtOnce() {
        val waits = ArrayList<Long>()
        for (dark in 40..57 step 4) {
            standbyRun(options, attached = false) { run ->
                run.pair.runFor(5.seconds)
                run.pair.deadClientPorts += run.pair.clientPort()
                run.pair.defaultDark = true
                run.pair.clientSocketFull = true
                run.pair.runFor(dark.seconds)
                run.pair.defaultDark = false
                run.pair.clientSocketFull = false
                val from = run.pair.now()
                run.pair.runUntil(within = 1.minutes) { run.pair.promotedAt > from }
                waits += (run.pair.now() - from) / 1_000_000L
            }
        }
        println("[held] asked and answered, ms after the socket had room: $waits")
        assertTrue(waits.max() <= AT_ONCE.inWholeMilliseconds, "$waits ms after the socket had room")
    }

    private val options = STANDBY_OPTIONS.withIdleTimeout((IdleTimeout.After.of(2.hours) as IdleTimeout.After.Made.Ok).timeout)

    private companion object {
        /** A round trip, and the time until the loop looks at the socket again. */
        val AT_ONCE: Duration = 500.milliseconds
    }
}
