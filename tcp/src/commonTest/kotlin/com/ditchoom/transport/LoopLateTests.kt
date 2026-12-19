@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, InternalIoApi::class)

package com.ditchoom.transport

import com.ditchoom.tcp.TcpReads

import com.ditchoom.buffer.MiB
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LateLoop
import com.ditchoom.io.LateLoopFact
import com.ditchoom.io.LoopWaitedOn
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.Where
import com.ditchoom.tcp.Tcp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The loop that serves a TCP connection ran late: the connection's observer is told [LoopLate], and an unobserved one tells nothing. */
class LoopLateTests {
    private val at = Where.Link("tcp#3")
    private val report = LateLoop("tcp-loop-1", 5.seconds, 1.seconds, LoopWaitedOn.Deadline, 12L)

    private fun reads() =
        TcpReads(
            object : ChunkReads {
                override suspend fun next(deadline: Duration): Any = error("no reads here")
            },
        )

    @Test
    fun anObservedConnectionIsToldHowLateItsLoopRanAndWhatItWaitedOn() {
        val recorder = Recorder(1.MiB, WhenFull.DropOldest)
        val config = TransportConfig.Default.observe(Tcp.Warning, recorder)
        val reads = reads()
        reads.observe(config.watch, at, Tcp)
        reads.late(report)
        val facts = recorder.recording().of(Tcp).map { it.fact }
        val fact = assertIs<LoopLate>(facts.single())
        assertEquals(5.seconds, fact.late)
        assertEquals(1.seconds, fact.bound)
        assertEquals(LoopWaitedOn.Deadline, fact.waitedOn)
        assertEquals(at, fact.at)
        assertEquals(Level.Warning, fact.level)
        assertTrue(fact is LateLoopFact)
    }

    @Test
    fun aConnectionNobodyObservesTellsNothingAndMakesNothing() {
        // No observer: the call is one type check, and it does not throw.
        reads().late(report)
    }
}
