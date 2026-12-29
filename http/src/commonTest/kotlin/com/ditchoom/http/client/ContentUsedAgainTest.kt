@file:OptIn(InternalIoApi::class, InternalBufferApi::class, ExperimentalSansIoApi::class, EngineApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.RunRelease
import com.ditchoom.buffer.pool.byteSegmentsOfRun
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Renewal
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.pipe.ReadTurns
import com.ditchoom.io.retainAll
import com.ditchoom.outcome.End
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.testkit.VirtualClock
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** A content is another call's only once every read of the last one is over: each order of a read and the renewal, forced. */
class ContentUsedAgainTest {
    private val content = LentContent(BufferFactory.managed(), VirtualClock()).also { it.begins() }
    private val reads = content.scopedReads
    private val closed = ArrayList<Int>()

    /** One byte, [value]; [released] is told as it is given back. */
    private fun piece(
        value: Int,
        released: () -> Unit = {},
    ): ByteSegments {
        val bytes = BufferFactory.managed().allocate(1.bytes)
        bytes.writeByte(value.toByte())
        bytes.resetForRead()
        return byteSegmentsOfRun(
            bytes,
            RunRelease {
                closed += value
                released()
            },
        )
    }

    /** Whoever has the content next: the pieces of its answer, if it got the content. */
    private fun nextCall(): Renewal =
        content.renew().also {
            if (it == Renewal.Renewed) {
                content.begins()
                content.deliver(piece(NEXT))
            }
        }

    /** What a read is lent now, or nothing. */
    private fun read(): List<Int> {
        if (reads.takeNow(1) !== reads) return emptyList()
        return listOf(reads.lent.readByte().toInt()).also { reads.readDone() }
    }

    @Test
    fun aTakeThatLooksAtItsReaderOnceMoreIsStillARead() {
        val answers = ArrayList<Renewal>()
        content.tells(
            object : ReadTurns {
                override fun waits() = Unit

                override fun took() = content.leave()

                override fun gaveUp() = Unit
            },
        )
        content.deliver(piece(1))
        // Given back by the last look of the take: the next call begins in the middle of it.
        content.deliver(piece(2) { answers += nextCall() })
        content.ended(End.PeerFinished)
        assertEquals(listOf(1), read())
        assertEquals(listOf(Renewal.InUse), answers)
        assertEquals(listOf(2, 1), closed, "each piece of the one answer once, and none of the next")
    }

    @Test
    fun aReadThatWaitedAndHasNotGoneOnYetIsStillARead() {
        assertEquals(true, reads.isNotNow(reads.takeNow(1)))
        content.deliver(piece(1))
        content.ended(End.PeerFinished)
        content.leave()
        assertEquals(Renewal.InUse, nextCall())
        val got = reads.landed(NotNow, 1)
        assertEquals(false, got === reads, "the read that goes on is lent nothing more")
        assertEquals(listOf(1), closed)
    }

    @Test
    fun aContentWhoseReadsAreOverIsTheNextCalls() {
        content.deliver(piece(1))
        content.deliver(piece(2))
        content.ended(End.PeerFinished)
        assertEquals(listOf(1), read())
        content.leave()
        assertEquals(listOf(1, 2), closed)
        assertEquals(Renewal.Renewed, nextCall())
        assertEquals(listOf(NEXT), read())
    }

    @Test
    fun aReadOfEverythingThatFailedSaysNothingOfTheNextContent() =
        runTest {
            content.deliver(piece(1))
            content.deliver(piece(2))
            content.ended(End.PeerFinished)
            assertIs<End.Overrun>(content.retainAll(1.bytes).fold({ "all" }, { it }))
            content.leave()
            assertEquals(Renewal.Renewed, nextCall())
            content.ended(End.PeerFinished)
            assertEquals(1L, content.retainAll(1.bytes).fold({ kept -> kept.size.inWholeBytes.also { kept.close() } }, { it }))
        }

    private companion object {
        const val NEXT = 9
    }
}
