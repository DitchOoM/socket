@file:OptIn(
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.orReturn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A TCP connection's frames handed to a quick callback that replies without suspending: on every platform the same frames, the
 * same replies, in the sender's order, whether the callback runs on the connection's own thread or on a worker.
 */
class TcpFrameHandlerTests {
    private suspend fun readTicks(
        wire: Wire,
        count: Int,
    ): List<Int> {
        // The client's own: a TickCodec decodes into one Tick it keeps, and the server's decodes at the same time.
        val codec = TickCodec()
        val ids = ArrayList<Int>()
        repeat(count) {
            wire.client
                .read(codec) { tick: Tick -> ids += tick.id }
                .orReturn { error("read failed: $it") }
        }
        return ids
    }

    @Test
    fun everyFrameIsAnsweredInTheSendersOrder() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val wire = Wire(leakedConfig())
            wire.open()
            try {
                val codec = TickCodec()
                val seen = ArrayList<Int>()
                assertEquals(
                    TcpReceiving.Receiving,
                    wire.served.receiveFrames(codec) { tick: Tick, reply ->
                        seen += tick.id
                        reply.queue(tick, codec)
                    },
                )
                for (id in 1..20) {
                    wire.client
                        .write(
                            Tick().also {
                                it.id = id
                                it.payload = 24
                            },
                            codec,
                        ).orReturn { error("send $it") }
                }
                assertEquals((1..20).toList(), withTimeout(10.seconds) { readTicks(wire, 20) })
                assertEquals((1..20).toList(), seen)
            } finally {
                wire.close()
            }
        }

    @Test
    fun aFrameSplitAcrossReadsIsOneCallbackWithTheWholeFrame() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val wire = Wire(leakedConfig())
            wire.open()
            try {
                // The receiver's look at the first 5 bytes is what says they arrived alone: the rest is sent after it.
                val sawPartial = CompletableDeferred<Unit>()
                val codec = TickCodec(onLook = { available -> if (available == 5) sawPartial.complete(Unit) })
                var calls = 0
                wire.served.receiveFrames(codec) { tick: Tick, reply ->
                    calls++
                    reply.queue(tick, codec)
                }
                val whole = BufferFactory.Default.allocate(32.bytes)
                codec.encode(
                    whole,
                    Tick().also {
                        it.id = 7
                        it.payload = 24
                    },
                    com.ditchoom.buffer.codec.EncodeContext.Empty,
                )
                whole.resetForRead()
                val total = whole.limit()
                whole.setLimit(5)
                // The first bytes must reach the receiver alone: the rest follows once they have.
                wire.client.write(whole).orReturn { error("send $it") }
                whole.setLimit(total)
                withTimeout(10.seconds) { sawPartial.await() }
                wire.client.write(whole).orReturn { error("send $it") }
                assertEquals(listOf(7), withTimeout(10.seconds) { readTicks(wire, 1) })
                assertEquals(1, calls)
            } finally {
                wire.close()
            }
        }

    @Test
    fun aCallbackIsToldOnceWhenThePeerFinishes() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val wire = Wire(leakedConfig())
            wire.open()
            try {
                val codec = TickCodec()
                val ended = CompletableDeferred<End>()
                wire.served.receiveFrames(
                    codec,
                    handler =
                        object : TcpFrameHandler<Tick> {
                            override suspend fun onFrame(
                                value: Tick,
                                reply: com.ditchoom.tcp.TcpReply,
                            ) = Unit

                            override fun onEnd(end: End) {
                                ended.complete(end)
                            }
                        },
                )
                wire.client.close()
                assertIs<End>(withTimeout(10.seconds) { ended.await() })
            } finally {
                wire.close()
            }
        }

    /** "Called once, last": a throw of the handler ends the connection, and the handler is told how, once, like any other end. */
    @Test
    fun aCallbackThatThrewIsToldTheEndOnce() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val wire = Wire(leakedConfig())
            wire.open()
            try {
                val codec = TickCodec()
                val ended = CompletableDeferred<End>()
                var told = 0
                wire.served.receiveFrames(
                    codec,
                    handler =
                        object : TcpFrameHandler<Tick> {
                            override suspend fun onFrame(
                                value: Tick,
                                reply: com.ditchoom.tcp.TcpReply,
                            ): Unit = throw IllegalStateException("the app's bug")

                            override fun onEnd(end: End) {
                                told++
                                ended.complete(end)
                            }
                        },
                )
                wire.client
                    .write(
                        Tick().also {
                            it.id = 1
                            it.payload = 8
                        },
                        codec,
                    ).orReturn { error("send $it") }
                assertIs<End.Threw>(withTimeout(10.seconds) { ended.await() })
                wire.client.close()
                assertEquals(1, told)
            } finally {
                wire.close()
            }
        }

    @Test
    fun aCallbackThatThrowsEndsTheConnection() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val wire = Wire(leakedConfig())
            wire.open()
            try {
                val codec = TickCodec()
                wire.served.receiveFrames(codec) { _: Tick, _ -> throw IllegalStateException("the app's bug") }
                wire.client
                    .write(
                        Tick().also {
                            it.id = 1
                            it.payload = 8
                        },
                        codec,
                    ).orReturn { error("send $it") }
                val outcome = withTimeout(10.seconds) { wire.client.read { remaining } }
                assertTrue(outcome.fold({ false }, { true }), "the reset reached the peer: $outcome")
            } finally {
                wire.close()
            }
        }

    @Test
    fun aReplyCodecWhoseMaximumIsPastTheReplyBufferCapIsRefusedAtSetup() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val wire = Wire(leakedConfig())
            wire.open()
            try {
                val codec = TickCodec()
                val big =
                    TickCodec(
                        com.ditchoom.buffer.codec.WireSize
                            .exact(2_048.bytes),
                        com.ditchoom.io.decode.DecodeCost.Parse,
                    )
                val refused =
                    wire.served.receiveFrames(codec, maxReplyBytes = 1_024.bytes, replies = listOf(big)) { _: Tick, _ -> }
                assertEquals(TcpReceiving.NotReceiving.ReplyTooLarge(2_048.bytes, 1_024.bytes), refused)
                // Nothing was installed: the connection still takes a receiver.
                assertEquals(TcpReceiving.Receiving, wire.served.receiveFrames(codec) { _: Tick, _ -> })
            } finally {
                wire.close()
            }
        }
}
