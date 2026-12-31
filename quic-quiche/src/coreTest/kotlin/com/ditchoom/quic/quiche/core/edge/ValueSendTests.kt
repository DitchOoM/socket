package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.NeverThis
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamSend
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.read
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A value sent on a stream is encoded on the caller's thread and queued whole or not at all: it arrives whole and in
 * order, one over the bound is a value refusal that leaves the direction open, and an encoder's own failure is rethrown
 * unchanged with nothing queued. Each test's server reads every frame with `receive(Framed)` until the stream ends.
 */
class ValueSendTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun valuesArriveWholeAndInOrderAndTheLastCarriesTheFin() =
        withFramesServer { send, frames ->
            assertSame<StreamSend>(StreamSend.Queued, send.seam.tryWriteValue("first", Framed))
            val long = "x".repeat(LONG) + "é"
            assertSame<StreamWrite>(StreamWrite.Written, send.seam.writeValue(long, Framed))
            assertSame<StreamWrite>(StreamWrite.Written, send.seam.writeValue("last", Framed, SendEnd.Finish))
            assertEquals(Frames(listOf("first", long, "last"), ScopedRead.End.PeerFinished), frames())
        }

    @Test
    fun aValueOverTheBoundIsTooLargeQueuesNothingAndLeavesTheDirectionOpen() =
        withFramesServer { send, frames ->
            assertEquals<StreamSend>(NeverThis.TooLarge(OVER.bytes, VALUE_MAX_BYTES.bytes), send.seam.tryWriteValue(Unit, Filler(OVER)))
            val counted = Filler(OVER + EXTRA, WireSize.atLeast(ByteCount.ZERO))
            assertEquals<StreamSend>(
                NeverThis.TooLarge((OVER + EXTRA).bytes, VALUE_MAX_BYTES.bytes),
                send.seam.tryWriteValue(Unit, counted),
            )
            assertEquals<StreamWrite>(NeverThis.TooLarge(OVER.bytes, VALUE_MAX_BYTES.bytes), send.seam.writeValue(Unit, Filler(OVER)))
            assertSame<StreamWrite>(StreamWrite.Written, send.seam.writeValue("after", Framed, SendEnd.Finish))
            assertEquals(Frames(listOf("after"), ScopedRead.End.PeerFinished), frames())
        }

    @Test
    fun anEncodersOwnFailureIsRethrownUnchangedAndQueuesNothing() =
        withFramesServer { send, frames ->
            val own = IllegalArgumentException("the encoder's own")
            assertSame(own, assertFailsWith<IllegalArgumentException> { send.seam.tryWriteValue(Unit, Refusing(own)) })
            assertSame(own, assertFailsWith<IllegalArgumentException> { send.seam.writeValue(Unit, Refusing(own)) })
            assertSame<StreamWrite>(StreamWrite.Written, send.seam.writeValue("after", Framed, SendEnd.Finish), "the sender was given back")
            assertEquals(Frames(listOf("after"), ScopedRead.End.PeerFinished), frames())
        }

    @Test
    fun bytesSentWholeAreNotMovedAndAWriteWithFinishEndsTheStream() =
        withFramesServer { send, frames ->
            val one = bytes(Framed.bytesOf("one"))
            assertSame<StreamSend>(StreamSend.Queued, send.seam.tryWriteValue(one, SendEnd.More))
            assertEquals(0, one.position(), "the caller's buffer did not move")
            one.freeNativeMemory()
            assertSame<StreamWrite>(StreamWrite.Written, send.seam.writeAndFree(bytes(Framed.bytesOf("two")), SendEnd.Finish))
            assertEquals(Frames(listOf("one", "two"), ScopedRead.End.PeerFinished), frames())
        }

    /** The frames a stream carried, and how it ended. */
    data class Frames(
        val values: List<String>,
        val end: ScopedRead.NoData,
    )

    private fun withFramesServer(body: suspend (com.ditchoom.quic.QuicSendStream, suspend () -> Frames) -> Unit) =
        recordedBlocking {
            val got = Channel<Frames>(Channel.UNLIMITED)
            withCoreServer(realClock, onConnection = { core ->
                core.public().acceptEachStream { got.send(framesOf(receiveOf(this))) }
            }) { server ->
                val client = connect(server.port)
                val (send, _) = client.open().orFail()
                body(send) { withTimeout(WAIT) { got.receive() } }
                client.close()
            }
        }

    private suspend fun connect(port: Int): QuicConnection = connectCore(realClock, port, loops = loops).connection.public()

    private fun <S> Outcome<S, StreamNotOpened>.orFail(): S = getOrElse { throw AssertionError("no stream was opened: $it") }

    internal companion object {
        const val LONG = 3_000
        const val OVER = VALUE_MAX_BYTES + 1
        const val EXTRA = 4
        const val MAX_FRAME = 16_384
        val WAIT = 30.seconds

        fun receiveOf(incoming: QuicIncomingStream): QuicReceiveStream =
            when (incoming) {
                is QuicStream -> incoming.receive
                is QuicReceiveStream -> incoming
            }

        /** Every frame [receive] carries, read with `receive(Framed)`, and why it gave no more. */
        suspend fun framesOf(
            receive: QuicReceiveStream,
            maxFrameBytes: ByteCount = MAX_FRAME.bytes,
        ): Frames {
            val values = mutableListOf<String>()
            while (true) {
                val end = receive.seam.read(Framed, maxFrameBytes).getOrElse { return Frames(values, it) }
                values.add(end)
            }
        }

        fun bytes(content: ByteArray): PlatformBuffer =
            BufferFactory.deterministic().allocate(content.size.bytes).apply {
                writeBytes(content)
                resetForRead()
            }
    }
}
