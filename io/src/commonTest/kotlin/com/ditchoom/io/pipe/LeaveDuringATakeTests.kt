@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class, InternalIoApi::class, InternalBufferApi::class)

package com.ditchoom.io.pipe

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.writeText
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.FactoryChunkMemory
import com.ditchoom.io.chunk.ReceiveChunkPool
import com.ditchoom.outcome.End
import com.ditchoom.sansio.testkit.VirtualClock
import kotlin.test.Test
import kotlin.test.assertEquals

/** The order of a take and a leave, forced: who closes which piece. */
class LeaveDuringATakeTests {
    @Test
    fun aTakeAndALeaveCloseEachPieceOnce() {
        val chunks = ReceiveChunkPool(64, PIECES, FactoryChunkMemory(BufferFactory.Default)) { }
        val inbox = PieceInbox(VirtualClock())
        // Told in the middle of a take, which is where another thread's leave comes.
        inbox.turns =
            object : ReadTurns {
                override fun waits() = Unit

                override fun took() = inbox.leave()

                override fun gaveUp() = Unit
            }
        repeat(PIECES) {
            val chunk = chunks.acquire({ it }, { null }, { null })!!
            chunk.buffer.writeText("abc")
            inbox.deliver(chunk.keep(0, 3))
            chunk.release()
        }
        inbox.ended(End.PeerFinished)
        val reads = PieceSource(inbox)
        val taken = reads.now()
        assertEquals(1, chunks.lentNow, "chunks out: that of the piece the read has")
        reads.giveBack(taken as ReadBuffer)
        reads.left()
        assertEquals(0, chunks.lentNow, "chunks out once the read is over")
        chunks.close()
    }

    private companion object {
        const val PIECES = 4
    }
}
