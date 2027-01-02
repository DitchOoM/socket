@file:OptIn(
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.codec.ViewCodec
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.orReturn
import com.ditchoom.testkit.net.FakeNetwork
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * What an application that answers frames relies on, on every engine and on the simulated network: frames of 64 bytes to 256 KiB, small
 * and large ones in one piece, are echoed by `receiveFrames`; every answer comes, in order, with the bytes of its own frame, from whatever
 * dispatcher it is sent, and the end of the client's direction is told after them.
 */
@OptIn(ExperimentalAtomicApi::class)
class FrameEchoTests {
    /** [words] four-byte words after its id, each of which says whose it is. */
    private class Frame(
        var id: Int = 0,
        var words: Int = 0,
        var firstWrong: Int = NONE,
    )

    private class FrameCodec :
        Codec<Frame>,
        ViewCodec<Frame>,
        FrameDetector {
        private val reused = Frame()
        override val wireSize: WireSize = WireSize.atLeast(HEADER.bytes)

        override fun wireSize(
            value: Frame,
            context: EncodeContext,
        ): WireSize = WireSize.exact((HEADER + 4 * value.words).bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: Frame,
            context: EncodeContext,
        ) {
            buffer.writeInt(HEADER + 4 * value.words)
            buffer.writeInt(value.id)
            for (at in 0 until value.words) buffer.writeInt(word(value.id, at))
        }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Frame {
            reused.words = (buffer.readInt() - HEADER) / 4
            reused.id = buffer.readInt()
            reused.firstWrong = NONE
            for (at in 0 until reused.words) {
                if (buffer.readInt() != word(reused.id, at) && reused.firstWrong == NONE) reused.firstWrong = at
            }
            return reused
        }

        override fun frameSize(
            stream: StreamProcessor,
            baseOffset: Int,
        ): FrameSize =
            if (stream.available() < baseOffset + 4) FrameSize.NeedsMoreData else FrameSize.declared(0, stream.peekInt(baseOffset).toLong())

        private fun word(
            id: Int,
            at: Int,
        ): Int = id * 1_000_003 + at
    }

    /** Where a handler sends its answer from: its own context, or a dispatcher it goes to for the call. */
    private enum class Answers { InPlace, FromAnotherDispatcher }

    @Test
    fun everyFrameIsAnsweredWithItsOwnBytes() = overSockets { echo(it, ROUNDS, Answers.InPlace) }

    @Test
    fun everyFrameIsAnsweredFromAnotherDispatcher() = overSockets { echo(it, ROUNDS, Answers.FromAnotherDispatcher) }

    /** Bounded by [runTest]'s own limit: a limit on its virtual time would pass while the feed's workers, which are real, still run. */
    @Test
    fun everyFrameIsAnsweredWithItsOwnBytesOnTheSimulatedNetwork() = simulated { echo(it, 2, Answers.InPlace) }

    @Test
    fun everyFrameIsAnsweredFromAnotherDispatcherOnTheSimulatedNetwork() = simulated { echo(it, 2, Answers.FromAnotherDispatcher) }

    @Test
    fun framesBeforeTheEndAreAnsweredBeforeItIsTold() = overSockets { answersThenTheEnd(it) }

    @Test
    fun framesBeforeTheEndAreAnsweredBeforeItIsToldOnTheSimulatedNetwork() = simulated { answersThenTheEnd(it) }

    private fun overSockets(block: suspend (Wire) -> Unit) =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            withTimeout(60.seconds) { block(Wire(leakedConfig())) }
        }

    private fun simulated(block: suspend (Wire) -> Unit) = runTest { block(Wire(leakedConfig(), VirtualWire(FakeNetwork(this), this))) }

    /** The client sends a round and finishes at once: it gets every answer, and only then is the handler told of the end. */
    private suspend fun answersThenTheEnd(wire: Wire) {
        wire.open()
        try {
            val told = CompletableDeferred<Pair<End, Int>>()
            val sent = AtomicInt(0)
            val serving = FrameCodec()
            val handler =
                object : TcpFrameHandler<Frame> {
                    override suspend fun onFrame(
                        value: Frame,
                        reply: TcpReply,
                    ) {
                        reply.send(value, serving)
                        sent.addAndFetch(1)
                    }

                    override fun onEnd(end: End) {
                        told.complete(end to sent.load())
                    }
                }
            assertEquals(TcpReceiving.Receiving, wire.served.receiveFrames(serving, handler = handler))
            coroutineScope {
                launch {
                    wire.client.asTestConnection().writeRound(FrameCodec(), 0)
                    wire.client.closeWrite().orReturn { error("end of the client's direction: $it") }
                }
                val codec = FrameCodec()
                val answered = ArrayList<Int>()
                repeat(SIZES.size) { nth ->
                    wire.client.read(codec) { frame: Frame -> answered += frame.id }.orReturn { error("answer $nth: $it") }
                }
                assertEquals(SIZES.indices.toList(), answered)
            }
            val (end, answers) = told.await()
            assertEquals(End.PeerFinished, end)
            assertEquals(SIZES.size, answers, "answers sent when the end was told")
        } finally {
            wire.close()
        }
    }

    /** All of a round in one buffer: a small frame and the large one behind it come in one piece. */
    private suspend fun TcpConnection.writeRound(
        codec: FrameCodec,
        round: Int,
    ) {
        val all = BufferFactory.Default.allocate(SIZES.sum().bytes)
        try {
            SIZES.forEachIndexed { i, size -> codec.encode(all, Frame(round * SIZES.size + i, (size - HEADER) / 4), EncodeContext.Empty) }
            all.resetForRead()
            write(all).orReturn { error("round $round: $it") }
        } finally {
            all.freeIfNeeded()
        }
    }

    private suspend fun echo(
        wire: Wire,
        rounds: Int,
        answers: Answers,
    ) {
        wire.open()
        try {
            val wrong = ArrayList<String>()
            val serving = FrameCodec()
            assertEquals(
                TcpReceiving.Receiving,
                wire.served.receiveFrames(serving) { frame: Frame, reply ->
                    if (frame.firstWrong != NONE) wrong += "frame ${frame.id} arrived wrong from word ${frame.firstWrong}"
                    when (answers) {
                        Answers.InPlace -> reply.send(frame, serving)
                        Answers.FromAnotherDispatcher -> withContext(Dispatchers.Default) { reply.send(frame, serving) }
                    }
                },
            )
            val answered = ArrayList<Pair<Int, Int>>()
            coroutineScope {
                launch {
                    val codec = FrameCodec()
                    repeat(rounds) { round ->
                        wire.client.asTestConnection().writeRound(codec, round)
                    }
                }
                val codec = FrameCodec()
                repeat(rounds * SIZES.size) { nth ->
                    wire.client
                        .read(codec) { frame: Frame ->
                            if (frame.firstWrong != NONE) wrong += "answer ${frame.id} came wrong from word ${frame.firstWrong}"
                            answered += frame.id to HEADER + 4 * frame.words
                        }.orReturn { error("answer $nth: $it") }
                }
            }
            assertEquals(emptyList(), wrong)
            assertEquals(List(rounds * SIZES.size) { it to SIZES[it % SIZES.size] }, answered)
        } finally {
            wire.close()
        }
    }

    private companion object {
        const val HEADER = 8
        const val NONE = -1
        const val ROUNDS = 40

        val SIZES = listOf(64, 256 * 1024, 64, 100, 4 * 1024, 64, 32 * 1024, 64, 64 * 1024, 1_024)
    }
}
