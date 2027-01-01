@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class, InternalIoApi::class, InternalBufferApi::class)

package com.ditchoom.io.pipe

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.writeText
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.FactoryChunkMemory
import com.ditchoom.io.chunk.ReceiveChunkPool
import com.ditchoom.sansio.testkit.VirtualClock
import kotlin.test.Test
import kotlin.test.assertEquals

/** Whoever looks at an inbox from another thread sees a piece, or was told that it was taken: never neither. */
class ReadTurnsTests {
    @Test
    fun aPieceIsToldTakenWhileItIsStillThere() {
        val chunks = ReceiveChunkPool(64, 2, FactoryChunkMemory(BufferFactory.Default)) { }
        val inbox = PieceInbox(VirtualClock())
        val seen = ArrayList<Boolean>()
        inbox.turns =
            object : ReadTurns {
                override fun waits() = Unit

                override fun took() {
                    seen += inbox.holdsPieces()
                }

                override fun gaveUp() = Unit
            }
        val reads = PieceSource(inbox)
        reads.now().let { }
        val chunk = chunks.acquire({ it }, { null }, { null })!!
        chunk.buffer.writeText("abc")
        inbox.deliver(chunk.keep(0, 3))
        chunk.release()
        reads.now().let { }
        assertEquals(listOf(true), seen, "told once, for the piece, before it was gone; not for the look that found nothing")
        inbox.leave()
        reads.left()
        chunks.close()
    }
}
