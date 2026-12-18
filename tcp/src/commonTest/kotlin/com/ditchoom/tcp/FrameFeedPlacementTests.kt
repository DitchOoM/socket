@file:OptIn(
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.io.decode.DecodeCost
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.FrameDelivery
import com.ditchoom.transport.FrameFeed
import com.ditchoom.transport.KeptChunks
import com.ditchoom.transport.ReplyNow
import com.ditchoom.transport.TcpFrameCallback
import com.ditchoom.transport.TcpReply
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Where a frame runs, forced and not timed: the test is the connection's thread (it calls [FrameFeed.onChunk]) and the worker is a
 * scope on virtual time, so which of the two ran a frame is the order the test calls them in.
 */
class FrameFeedPlacementTests {
    private val scheduler = TestCoroutineScheduler()
    private val sends = ArrayList<Int>()

    private fun chunk(vararg frames: Pair<Int, Int>): PlatformBuffer {
        val codec = TickCodec()
        val buffer = BufferFactory.Default.allocate(frames.sumOf { it.second + TickCodec.HEADER }.bytes)
        for ((id, payload) in frames) {
            codec.encode(
                buffer,
                Tick().also {
                    it.id = id
                    it.payload = payload
                },
                EncodeContext.Empty,
            )
        }
        buffer.resetForRead()
        return buffer
    }

    /** A feed over [wire]'s client as its link (nothing is written to it) whose callback records where each frame ran. */
    private fun feed(
        wire: Wire,
        ran: MutableList<String>,
        replying: Boolean = false,
        onCaller: () -> Boolean,
    ): FrameFeed<Tick> {
        val codec = TickCodec(WireSize.atLeast(8.bytes), DecodeCost.Transform)
        val feed =
            FrameFeed(
                decoder = codec,
                framing = codec,
                maxFrameBytes = (1 shl 20).bytes,
                delivery =
                    FrameDelivery.Quick(
                        object : TcpFrameCallback<Tick> {
                            override fun onFrame(
                                value: Tick,
                                reply: TcpReply,
                            ) {
                                ran += "${value.id}:${if (onCaller()) "loop" else "worker"}"
                                if (replying) reply.trySend(value, codec)
                            }
                        },
                    ),
                link = wire.client,
                memory = BufferFactory.Default,
                clock = FixedClock,
                replyBytes = 1024.bytes,
                heldBoundNanos = Long.MAX_VALUE,
                watch = { _, _ -> },
                sent = { },
                received = { },
                failed = { throw it },
                scope = CoroutineScope(StandardTestDispatcher(scheduler)),
            )
        feed.attach(
            object : ReplyNow {
                override fun sendNow(
                    bytes: PlatformBuffer,
                    done: Runnable,
                ): Boolean {
                    sends += bytes.remaining()
                    return true
                }
            },
            Runnable { },
            KeptChunks { },
        )
        return feed
    }

    private object FixedClock : com.ditchoom.sansio.Clock {
        override fun now(): Nanos = Nanos(0L)

        override suspend fun sleepUntil(time: Nanos) = Unit
    }

    @Test
    fun aLargeFrameLeavesTheLoopAndOrderHoldsAndTheStageComesBackWhenTheWorkerCaughtUp() =
        runTestNoTimeSkipping {
            val wire = Wire(leakedConfig())
            wire.open()
            try {
                val ran = ArrayList<String>()
                var inPass = false
                val feed = feed(wire, ran) { inPass }

                fun pass(bytes: PlatformBuffer) {
                    inPass = true
                    try {
                        feed.onChunk(bytes)
                    } finally {
                        inPass = false
                    }
                }
                // A small frame is the connection's own, in the pass that read it.
                pass(chunk(1 to 48))
                assertEquals(listOf("1:loop"), ran)
                // A 64 KiB Transform frame is the worker's; a small one behind it waits its turn, never passing it.
                pass(chunk(2 to 64 * 1024))
                pass(chunk(3 to 48))
                assertEquals(listOf("1:loop"), ran, "the worker has not run yet")
                scheduler.advanceUntilIdle()
                assertEquals(listOf("1:loop", "2:worker", "3:worker"), ran)
                // The worker caught up and holds no part of a frame: the next small frame is the loop's again.
                pass(chunk(4 to 48))
                assertEquals(listOf("1:loop", "2:worker", "3:worker", "4:loop"), ran)
                feed.onEnd(End.PeerFinished)
            } finally {
                wire.close()
            }
        }

    @Test
    fun theRepliesOfOnePassLeaveInOneSendNotOnePerFrame() =
        runTestNoTimeSkipping {
            val wire = Wire(leakedConfig())
            wire.open()
            try {
                val ran = ArrayList<String>()
                val feed = feed(wire, ran, replying = true) { true }
                // Three small frames in one chunk: three callbacks and three replies, in one pass.
                feed.onChunk(chunk(1 to 24, 2 to 24, 3 to 24))
                assertEquals(listOf("1:loop", "2:loop", "3:loop"), ran)
                assertEquals(listOf(3 * (24 + TickCodec.HEADER)), sends, "one send of the pass's three replies")
                // A later pass is a later send.
                feed.onChunk(chunk(4 to 24))
                assertEquals(listOf(3 * (24 + TickCodec.HEADER), 24 + TickCodec.HEADER), sends)
                feed.onEnd(End.PeerFinished)
            } finally {
                wire.close()
            }
        }

    @Test
    fun aFrameThatArrivesInPartsIsHeldUntilItIsWholeAndThenDelivered() =
        runTestNoTimeSkipping {
            val wire = Wire(leakedConfig())
            wire.open()
            try {
                val ran = ArrayList<String>()
                val feed = feed(wire, ran) { true }
                val whole = chunk(7 to 48)
                val total = whole.limit()
                whole.setLimit(10)
                feed.onChunk(whole)
                assertEquals(emptyList(), ran)
                whole.setLimit(total)
                feed.onChunk(whole)
                assertEquals(listOf("7:loop"), ran)
                feed.onEnd(End.PeerFinished)
            } finally {
                wire.close()
            }
        }

    /**
     * The socket takes only part of a pass's replies and keeps the buffer; the next pass must not be handed that buffer again
     * (its position is how far the socket got): every byte goes out once and in order, and the buffer is the socket's until released.
     */
    @Test
    fun aPartiallySentReplyBufferIsNotHandedOutAgainBeforeItIsReleased() =
        runTestNoTimeSkipping {
            val wire = Wire(leakedConfig())
            wire.open()
            try {
                val out = ArrayList<Byte>()
                var held: PlatformBuffer? = null
                var done: Runnable? = null
                var handedWhileHeld = 0
                val codec = TickCodec(WireSize.atLeast(8.bytes), DecodeCost.Transform)
                val feed =
                    FrameFeed(
                        decoder = codec,
                        framing = codec,
                        maxFrameBytes = (1 shl 20).bytes,
                        callback =
                            object : TcpFrameCallback<Tick> {
                                override fun onFrame(
                                    value: Tick,
                                    reply: TcpReply,
                                ) {
                                    reply.trySend(value, codec)
                                }
                            },
                        link = wire.client,
                        memory = BufferFactory.Default,
                        clock = FixedClock,
                        replyBytes = 1024.bytes,
                        watch = { _, _ -> },
                        sent = { },
                        received = { },
                        failed = { throw it },
                        scope = CoroutineScope(StandardTestDispatcher(scheduler)),
                    )
                feed.attach(
                    object : ReplyNow {
                        override fun sendNow(
                            bytes: PlatformBuffer,
                            done: Runnable,
                        ): Boolean {
                            if (held != null) {
                                handedWhileHeld++
                                return true
                            }
                            // The socket takes half and keeps the rest until it calls done.
                            repeat(bytes.remaining() / 2) { out += bytes.readByte() }
                            held = bytes
                            this@FrameFeedPlacementTests.pendingDone = done
                            return false
                        }
                    },
                    Runnable { },
                )
                feed.onChunk(chunk(1 to 24))
                // Another pass while the socket still has the first one's buffer.
                feed.onChunk(chunk(2 to 24))
                assertEquals(0, handedWhileHeld, "the buffer the socket still holds was handed out again")
                // The socket finishes the rest, in place, and releases it.
                val rest = held!!
                while (rest.remaining() > 0) out += rest.readByte()
                done = pendingDone
                held = null
                done!!.run()
                val expected = chunk(1 to 24)
                val want = ArrayList<Byte>()
                while (expected.remaining() > 0) want += expected.readByte()
                assertEquals(want, out, "each byte of the first reply goes out once, in order")
                feed.onEnd(End.PeerFinished)
            } finally {
                wire.close()
            }
        }

    private var pendingDone: Runnable? = null
}
