@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, InternalQuicApi::class)

package com.ditchoom.quic

import com.ditchoom.outcome.End
import com.ditchoom.sansio.Disclosure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Where
import com.ditchoom.transport.InternalSocketApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class QuicFactTests {
    private val at = Where.Link("quic#7")

    @Test
    fun aPathChangeNamesItsReason() {
        assertEquals("Info quic#7 PathChanged(why=PeerMoved)", PathChanged(PathChange.PeerMoved, at).toString())
        assertEquals("Warning quic#7 PathFailed(why=ValidationFailed)", PathFailed(PathFailure.ValidationFailed, at).toString())
    }

    @Test
    fun aStreamThatAHandlerThrewFromIsItsTypeAndTheSizeOfItsMessageInProduction() {
        val line = StreamEnded(End.Threw(IllegalStateException("token=k3y9pqMARKED")), Where.Stream(at, 4)).toString()
        assertEquals("Problem quic#7/s4 StreamEnded(end=Threw(cause=IllegalStateException(<18 B>)))", line)
        assertFalse(line.contains("k3y9pqMARKED"))
    }

    @Test
    fun theSameStreamInATestShowsTheMessage() {
        val fact = StreamEnded(End.Threw(IllegalStateException("token=k3y9pqMARKED")), Where.Stream(at, 4))
        assertEquals(
            "Problem quic#7/s4 StreamEnded(end=Threw(cause=IllegalStateException(token=k3y9pqMARKED)))",
            Disclosure.Everything.print(fact),
        )
    }

    @Test
    fun aPeerViolationIsToldByItsRuleAndCode() {
        val line = QuicPeerViolated(QuicViolation.EngineClosed(0xa), at).toString()
        assertEquals(
            true,
            line.startsWith("Problem quic#7 QuicPeerViolated(violation=Failure/End/Broke/Violated/Quic/Engine/EngineClosed("),
            line,
        )
    }
}
