@file:OptIn(
    com.ditchoom.buffer.InternalBufferApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.Nanos
import com.ditchoom.testkit.FakeTcpConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlin.test.Test
import kotlin.test.assertEquals

/** The sender finished while the socket still has the last answers of a pass: the end is told once they are out. */
class FrameFeedLastAnswersTests {
    private object Still : com.ditchoom.sansio.Clock {
        override fun now(): Nanos = Nanos(0L)

        override suspend fun sleepUntil(time: Nanos) = Unit
    }

    @Test
    fun theEndIsToldOnceTheSocketHasTakenTheAnswers() {
        val scheduler = TestCoroutineScheduler()
        val sending = ArrayList<RepliesOut>()
        val ends = ArrayList<End>()
        val codec = TickCodec()
        val feed =
            FrameFeed(
                decoder = codec,
                framing = codec,
                maxFrameBytes = 1024.bytes,
                handler =
                    object : TcpFrameHandler<Tick> {
                        override suspend fun onFrame(
                            value: Tick,
                            reply: TcpReply,
                        ) = reply.trySend(value, TickCodec()).orReturn { error("no room: $it") }

                        override fun onEnd(end: End) {
                            ends += end
                        }
                    },
                link = FakeTcpConnection().connection,
                memory = BufferFactory.managed(),
                clock = Still,
                replyCap = 1024.bytes,
                heldBoundNanos = Long.MAX_VALUE,
                watch = { _, _ -> },
                sent = { },
                received = { },
                failed = { },
                scope = CoroutineScope(StandardTestDispatcher(scheduler)),
            )
        feed.attach(
            TestFeedPort(onLoop = { true }, send = { _, out ->
                sending += out
                false
            }),
        )
        val chunk = BufferFactory.managed().allocate(64.bytes)
        codec.encode(chunk, Tick().also { it.payload = 64 - TickCodec.HEADER }, EncodeContext.Empty)
        chunk.resetForRead()
        feed.onChunk(chunk)
        feed.onEnd(End.PeerFinished)
        scheduler.advanceUntilIdle()
        assertEquals(emptyList(), ends)
        sending.single().sent()
        scheduler.advanceUntilIdle()
        assertEquals(listOf<End>(End.PeerFinished), ends)
    }
}
