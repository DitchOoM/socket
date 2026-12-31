package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.orReturn
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** Replies queued in memory that the socket cannot be given as it lies are sent all the same, over the platform's own sockets. */
class ReplyMemoryOfAnyKindTests {
    /** A buffer that says nothing of where its bytes lie. */
    private class Opaque(
        private val inner: PlatformBuffer,
    ) : PlatformBuffer by inner

    /** The reply queue's first buffer is [Opaque]; what the connection reads into is not. */
    private object OpaqueReplies : BufferFactory by BufferFactory.Default {
        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer = BufferFactory.Default.allocate(size, byteOrder).let { if (size == REPLIES.bytes) Opaque(it) else it }
    }

    /**
     * The handler uses `send`, not `trySend`: a worker writes such a reply, and the client can have it, and its next frame can be here,
     * before that worker has said that the queue is free again. A `trySend` is refused then; [FrameFeedOrdersTests] forces that order.
     */
    @Test
    fun aReplyInMemoryTheSocketCannotTakeIsSent() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val wire = Wire(leakedConfig().withBufferFactory(OpaqueReplies))
            wire.open(leakedConfig())
            try {
                val codec = TickCodec()
                assertEquals(TcpReceiving.Receiving, wire.served.receiveFrames(codec) { t: Tick, reply -> reply.send(t, codec) })
                val got = ArrayList<Int>()
                for (id in 1..2) {
                    val tick =
                        Tick().also {
                            it.id = id
                            it.payload = 24
                        }
                    wire.client.write(tick, codec).orReturn { error("send $it") }
                    withTimeout(10.seconds) { wire.client.read(codec) { t: Tick -> got += t.id } }.orReturn { error("no reply: $it") }
                }
                assertEquals(listOf(1, 2), got)
            } finally {
                wire.close()
            }
        }

    private companion object {
        /** What a reply queue makes first. */
        const val REPLIES = 1_024
    }
}
