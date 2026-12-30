@file:OptIn(InternalSocketApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LateLoopFact
import com.ditchoom.io.LoopWaitedOn
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicTimerLate
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A deadline that runs long after its time is told, so that the next time every connection of a loop ends at once, the
 * facts say whether the loop's thread did not run. Virtual time makes the stall exact.
 */
class QuicTimerLateVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(2.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    private fun watched(into: MutableList<Observed>): Watch.On =
        assertIs<Watch.On>(
            Watch.of(
                Observer {
                    into += it
                },
                DrainStart { it.drain() },
            ),
        )

    @Test
    fun aDeadlineThatRunsOnTimeTellsNothing() {
        val seen = ArrayList<Observed>()
        VirtualPair.with(options, serverConfig = { ServerConfig(observe = watched(seen), clocks = it) }) { pair ->
            pair.accept()
            pair.runFor(1500.milliseconds)
            assertTrue(seen.isNotEmpty(), "the watch is on the server: it told its own facts")
            assertTrue(seen.none { it is QuicTimerLate }, "nothing ran late: $seen")
        }
    }

    @Test
    fun aDeadlineThatRunsSecondsAfterItsTimeIsToldOnceWithHowLate() {
        val seen = ArrayList<Observed>()
        VirtualPair.with(options, serverConfig = { ServerConfig(observe = watched(seen), clocks = it) }) { pair ->
            pair.accept()
            val stall = 5.seconds
            pair.stall(stall)
            val late = seen.filterIsInstance<QuicTimerLate>().single()
            assertEquals(1.seconds, late.bound)
            assertTrue(late.late > late.bound && late.late <= stall, "late by ${late.late} in a stall of $stall")
            assertIs<Where.Link>(late.at)
            // The one definition every loop's late fact shares: a reader of any layer's loop-late fact reads this one.
            assertEquals(LoopWaitedOn.Deadline, assertIs<LateLoopFact>(late).waitedOn)
        }
    }
}
