@file:OptIn(InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Clocks
import com.ditchoom.quic.QuicPeerViolated
import com.ditchoom.quic.QuicViolation
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Tolerable
import com.ditchoom.sansio.Violation
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.transport.InternalSocketApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.TestTimeSource

/** QUIC reports a violation coarsely and relaxes none: a peer's break is one `EngineClosed(code)` fact, a Problem. */
class QuicViolationReportTests {
    @Test
    fun theEngineClosingOverThePeerIsToldOnceAsAProblem() {
        val seen = ArrayList<Observed>()
        val watch = EdgeWatch(Clocks.System.marks)
        val on = Watch.of(Observer { seen += it }, DrainStart { it.drain() })
        assertIs<Watch.On>(on)
        watch.observe(on, Where.Link("quic#1"), BufferPool.io, TestTimeSource())
        watch.violated(0xA)
        val fact = assertIs<QuicPeerViolated>(seen.single())
        assertEquals(0xAL, assertIs<QuicViolation.EngineClosed>(fact.violation).transportErrorCode)
        assertEquals(Level.Problem, fact.level)
        assertEquals(0xAL, fact.violation.code.wire)
    }

    @Test
    fun nothingIsToldWithoutAnObserver() {
        EdgeWatch(Clocks.System.marks).violated(0xA)
    }

    @Test
    fun noQuicLeafIsRelaxable() {
        val leaf: Violation = QuicViolation.EngineClosed(0xA)
        assertTrue(leaf !is Tolerable<*>)
    }
}
