@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.bytes
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Where
import com.ditchoom.transport.Counted
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.UnfinishedWhy
import kotlin.test.Test
import kotlin.test.assertTrue

/** What a TCP connection left is told in typed parts: its unsent bytes, and the sent bytes no ACK covers or that nobody can see. */
class TcpUnfinishedFactTests {
    private val at = Where.Link("tcp#12")

    @Test
    fun aKnownCountOfSentBytesWithoutAnAckIsToldInBytes() {
        val line = describe(TcpUnfinished(at, UnfinishedWhy.Immediate, 40.bytes, Counted.Known(900.bytes)))
        assertTrue("notSent=40 B, sentNoAck=900 B" in line, line)
    }

    @Test
    fun aCountNobodyCanSeeIsToldAsNotVisibleNeverAsAGuess() {
        val line = describe(TcpUnfinished(at, UnfinishedWhy.Immediate, 40.bytes, Counted.NotVisible))
        assertTrue("sentNoAck=NotVisible" in line, line)
    }

    private fun describe(unfinished: TcpUnfinished): String = Told(at, unfinished).toString()

    private class Told(
        override val at: Where,
        val unfinished: TcpUnfinished,
    ) : Fact() {
        override val level: Level get() = Level.Info

        override fun write(out: FactWriter) = unfinished.describe(out)
    }
}
