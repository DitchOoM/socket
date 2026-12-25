@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class, ExperimentalIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.io.wait

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.io.ByteIn
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.Unclaimed
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.message.Boundary
import com.ditchoom.io.message.ChannelReader
import com.ditchoom.io.message.MessageIn
import com.ditchoom.io.message.MessageLimit
import com.ditchoom.io.message.MessagePiece
import com.ditchoom.io.message.MessagePieces
import com.ditchoom.io.message.ReceivedMessage
import com.ditchoom.io.message.readAll
import com.ditchoom.io.message.receive
import com.ditchoom.io.read
import com.ditchoom.io.testkit.wait.Documented
import com.ditchoom.io.testkit.wait.PeerScript
import com.ditchoom.io.testkit.wait.ReadsStop
import com.ditchoom.io.testkit.wait.Tie
import com.ditchoom.io.testkit.wait.WaitAnswer
import com.ditchoom.io.testkit.wait.WaitReader
import com.ditchoom.io.testkit.wait.WaitRule
import com.ditchoom.io.testkit.wait.WaitSubject
import com.ditchoom.io.testkit.wait.WaitSuite
import com.ditchoom.io.testkit.wait.WaitWire
import com.ditchoom.io.testkit.wait.handClock
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

private fun bufferOf(bytes: List<Int>): ReadBuffer {
    val b = BufferFactory.managed().allocate(bytes.size.coerceAtLeast(1).bytes)
    for (byte in bytes) b.writeByte(byte.toByte())
    b.resetForRead()
    return b
}

private fun ints(buffer: ReadBuffer): List<Int> = List(buffer.remaining()) { buffer.readByte().toInt() and 0xFF }

/** The chunks of a stream: a wait for the next one is bounded by its deadline, on the scheduler's time, and takes nothing it did not wait for. */
private class ChunkSource : ChunkReads {
    val arrivals = Unclaimed<ReadBuffer>()

    override suspend fun next(deadline: Duration): Any {
        if (!arrivals.isReady) withTimeoutOrNull(deadline) { arrivals.awaitReady() } ?: return DeadlinePassed(0)
        return arrivals.poll({ it }, { DeadlinePassed(0) })
    }
}

private fun TestScope.byteIn(script: PeerScript): ByteIn {
    val source = ChunkSource()
    script.playInto(this) { source.arrivals.offer(bufferOf(it)) }
    return object : ByteIn {
        override val readPolicy: Deadline = Deadline.UntilClosed
        override val scopedReads: ScopedReads = ChunkedReads(source, clock = handClock())
    }
}

private fun Failure.answer(): WaitAnswer = if (this is DeadlinePassed) WaitAnswer.Passed else WaitAnswer.Ended("$this")

/** A read that waits until three bytes are there, over a link whose bytes come in chunks. */
internal object ByteInAtLeastWait : WaitSubject {
    override val name = "io ByteIn.read(atLeast)"
    override val readsStop =
        ReadsStop.Cannot(
            "the wait is the deadline of one call: while this side does not read there is no call that waits",
        )
    override val rule = WaitRule.OneEndInAll
    override val documented =
        Documented.Stated("Deadline.Within (io)", "Each call waits at most [duration], in all.")
    override val wire = WaitWire(answer = listOf(1, 2, 3), content = listOf(1, 2, 3), contentFrom = 0)
    override val tie = Tie.DeadlineFirst

    override fun TestScope.open(script: PeerScript): WaitReader {
        val link = byteIn(script)
        return object : WaitReader {
            override suspend fun read(deadline: Duration): WaitAnswer =
                link.read(Deadline.Within(deadline), atLeast = 3) { ints(copy()) }.fold({ WaitAnswer.Answered(it) }, { it.answer() })
        }
    }
}

class ByteInAtLeastWaitTests : WaitSuite(ByteInAtLeastWait)

/** Frames of a 2-byte length, which a link joins when they arrive in pieces. */
private object Framed : Decoder<List<Int>>, FrameDetector {
    override fun frameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): FrameSize {
        if (stream.available() - baseOffset < 2) return FrameSize.NeedsMoreData
        return FrameSize.declared(2, (stream.peekShort(baseOffset).toInt() and 0xFFFF).toLong())
    }

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): List<Int> {
        val length = buffer.readShort().toInt() and 0xFFFF
        return List(length) { buffer.readByte().toInt() and 0xFF }
    }
}

/** The next whole message of a codec, a frame of a 2-byte length, found by the link as its pieces come. */
internal object CodecFrameWait : WaitSubject {
    override val name = "io ByteIn.read(decoder)"
    override val readsStop =
        ReadsStop.Cannot(
            "the wait is the deadline of one call: while this side does not read there is no call that waits",
        )
    override val rule = WaitRule.OneEndInAll
    override val documented =
        Documented.Stated("Deadline.Within (io)", "Each call waits at most [duration], in all.")
    override val wire = WaitWire(answer = listOf(0, 3, 7, 8, 9), content = listOf(7, 8, 9), contentFrom = 2)
    override val tie = Tie.DeadlineFirst

    override fun TestScope.open(script: PeerScript): WaitReader {
        val link = byteIn(script)
        return object : WaitReader {
            override suspend fun read(deadline: Duration): WaitAnswer =
                link.read(Framed, policy = Deadline.Within(deadline)) { it }.fold({ WaitAnswer.Answered(it) }, { it.answer() })
        }
    }
}

class CodecFrameWaitTests : WaitSuite(CodecFrameWait)

/** The pieces of a message channel: what the engine hands the library one piece at a time, each wait bounded by its deadline. */
internal class PieceEngine(
    private val size: Int,
) : MessagePieces<Unit> {
    val arrivals = Unclaimed<List<Int>>()
    private val holder = MessagePiece(Unit)
    private var inMessage = 0

    private fun piece(bytes: List<Int>): Any {
        inMessage += bytes.size
        val boundary = if (inMessage >= size) Boundary.End.also { inMessage = 0 } else Boundary.More
        return holder.set(Unit, bufferOf(bytes), boundary)
    }

    override fun now(): Any = arrivals.poll({ piece(it) }, { com.ditchoom.io.chunk.NotNow })

    override suspend fun next(deadline: Duration): Any {
        if (!arrivals.isReady) withTimeoutOrNull(deadline) { arrivals.awaitReady() } ?: return DeadlinePassed(0)
        return arrivals.poll({ piece(it) }, { DeadlinePassed(0) })
    }

    override fun stop(reason: End.Overrun) = Unit

    override fun readBy(reader: ChannelReader) = Unit
}

/** A message of three bytes, delivered in pieces; an empty piece is one that carries nothing. */
internal object MessageInWait : WaitSubject {
    override val name = "io MessageIn.receive"
    override val readsStop =
        ReadsStop.Cannot(
            "the wait is the deadline of one call: while this side does not read there is no call that waits",
        )
    override val rule = WaitRule.OneEndInAll
    override val documented =
        Documented.Stated("Deadline.Within (io), the policy of MessageIn.receive", "Each call waits at most [duration], in all.")
    override val wire =
        WaitWire(
            answer = listOf(7, 8, 9),
            content = listOf(7, 8, 9),
            contentFrom = 0,
            nothing = mapOf("empty piece" to emptyList()),
        )
    override val tie = Tie.DeadlineFirst

    override fun TestScope.open(script: PeerScript): WaitReader {
        val engine = PieceEngine(wire.answer.size)
        script.playInto(this) { engine.arrivals.offer(it) }
        val channel =
            object : MessageIn<Unit> {
                override val readPolicy: Deadline = Deadline.UntilClosed
                override val maxMessage: MessageLimit = MessageLimit.Default

                @InternalIoApi
                override val scopedMessages: ReceivedMessage<Unit> =
                    ReceivedMessage(engine, MessageLimit.Default, BufferFactory.managed(), handClock())
            }
        return object : WaitReader {
            override suspend fun read(deadline: Duration): WaitAnswer =
                channel
                    .receive(Deadline.Within(deadline)) { readAll() }
                    .fold({ whole -> whole.fold({ WaitAnswer.Answered(ints(it)) }, { it.answer() }) }, { it.answer() })
        }
    }
}

class MessageInWaitTests : WaitSuite(MessageInWait)
