package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.sansio.testkit.conformance.HeldMemory
import com.ditchoom.sansio.testkit.conformance.assertBoundIsHeld
import kotlin.test.Test

/** The bound counts what is really held ([assertBoundIsHeld]): the replies of a pass that the socket has not taken. */
class ReplyQueueHoldsItsBoundTest {
    @Test
    fun ofRepliesNobodySends() {
        val held = HeldMemory()
        val queue = ReplyQueue(held, CAP)
        val reply =
            BufferFactory.Default.allocate(REPLY.bytes).apply {
                while (hasRemaining()) writeByte(1)
                resetForRead()
            }
        // The next size up is made before the last is given back.
        assertBoundIsHeld("a pass's replies", held, bound = CAP.bytes, beside = CAP.bytes, least = REPLY.bytes) {
            repeat(1_000) { queue.trySend(reply) }
        }
        reply.freeIfNeeded()
    }

    private companion object {
        const val CAP = 64 * 1024
        const val REPLY = 5_500
    }
}
