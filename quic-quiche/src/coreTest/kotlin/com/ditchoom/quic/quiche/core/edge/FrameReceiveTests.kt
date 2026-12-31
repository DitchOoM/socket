@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.io.Deadline
import com.ditchoom.io.asTheAppThrewIt
import com.ditchoom.io.loop.Nanos
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.Gone
import com.ditchoom.quic.QuicAbortCodes
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicFrameFailure
import com.ditchoom.quic.QuicReadSeam
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.read
import com.ditchoom.quic.readKeeping
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds

/**
 * `receive(decoder, framing)` takes whole frames from a stream's kept bytes: a frame that arrives in pieces is decoded
 * once whole, a read of bytes takes its turn after a frame, and a frame that can never be read is a typed refusal.
 */
class FrameReceiveTests {
    @Test
    fun aFrameInPiecesIsReceivedWholeAndAReadOfBytesTakesItsTurn() {
        val first = Framed.bytesOf("a frame that arrives in two writes")
        val half = first.size / 2
        withStream(serve = { receive ->
            val a = receive.seam.read(Framed, MAX_FRAME.bytes).getOrElse { fail("no first frame: $it") }
            val b = receive.seam.read(Framed, MAX_FRAME.bytes).getOrElse { fail("no second frame: $it") }
            val tail = receive.seam.readKeeping { bytes -> ByteArray(bytes.remaining()) { bytes.readByte() }.decodeToString() }
            listOf(a, b, tail.getOrElse { fail("no tail: $it") }, receive.seam.read(Framed, MAX_FRAME.bytes).toString())
        }) { send ->
            write(send, first.copyOfRange(0, half))
            // Past the link's delay: the first piece was read, and no frame made of it, before the second is sent.
            pause()
            write(send, first.copyOfRange(half, first.size) + Framed.bytesOf("second") + "tail".encodeToByteArray(), SendEnd.Finish)
        }.also { assertEquals(listOf("a frame that arrives in two writes", "second", "tail", "PeerFinished"), it) }
    }

    /** The first byte, then half of the length, then the frame: each asks for more than the read before it, none begins the wait again. */
    @Test
    fun aFrameInPiecesIsWaitedForOnceHoweverOftenItsNeedGrows() {
        val frame = Framed.bytesOf("slow")
        withStream(serve = { receive ->
            val late = receive.seam.read(Framed, MAX_FRAME.bytes, Deadline.Within(PAUSE * 3)).toString()
            // What came is kept: the next read has the frame whole.
            late to receive.seam.read(Framed, MAX_FRAME.bytes, Deadline.Within(PAUSE * 3)).toString()
        }) { send ->
            for (piece in listOf(0..0, 1..1, 2..<frame.size)) {
                write(send, frame.sliceArray(piece))
                repeat(2) { pause() }
            }
        }.also { assertEquals("DeadlinePassed" to "Data(slow)", it) }
    }

    @Test
    fun aFrameOverTheBoundIsBrokenOversizedAndTheStreamIsStopped() {
        val stopped = CompletableDeferred<StreamWrite>()
        withStream(serve = { receive -> receive.seam.read(Framed, SMALL_BOUND.bytes).toString() }) { send ->
            write(send, Framed.bytesOf("y".repeat(SMALL_BOUND)))
            stopped.complete(writtenUntilRefused(send))
        }.also {
            assertEquals(
                ScopedRead.Broken(QuicFrameFailure.Oversized((SMALL_BOUND + 2L).bytes, SMALL_BOUND.toLong().bytes)).toString(),
                it,
            )
        }
        assertEquals<StreamWrite>(Gone.PeerStopped(QuicAbortCodes.Default.brokenFrame), stopped.getCompleted())
    }

    @Test
    fun theMostAStreamHoldsForOneFrameIsWhatItsReadsCanAskFor() = assertEquals(QuicReadSeam.MAX_FRAME_BYTES, ReadWant.FRAME_MAX_BYTES)

    @Test
    fun aBoundOverWhatAStreamHoldsForOneFrameIsRefusedNotCapped() {
        val over = QuicReadSeam.MAX_FRAME_BYTES + 1
        val stopped = CompletableDeferred<StreamWrite>()
        withStream(serve = { receive -> receive.seam.read(Framed, over.bytes).toString() }) { send ->
            write(send, Framed.bytesOf("small"))
            stopped.complete(writtenUntilRefused(send))
        }.also {
            assertEquals(
                ScopedRead
                    .Broken(
                        QuicFrameFailure.BoundOutOfRange(over.toLong().bytes, QuicReadSeam.MAX_FRAME_BYTES.toLong().bytes),
                    ).toString(),
                it,
            )
        }
        assertEquals<StreamWrite>(Gone.PeerStopped(QuicAbortCodes.Default.brokenFrame), stopped.getCompleted())
    }

    @Test
    fun aLengthPrefixOverTheCallersBoundIsBrokenFromThePrefixAlone() {
        val stopped = CompletableDeferred<StreamWrite>()
        val declared = Framed.bytesOf("p".repeat(PREFIXED))
        withStream(serve = { receive -> receive.seam.read(Framed, PREFIX_BOUND.bytes).toString() }) { send ->
            write(send, declared.copyOfRange(0, PREFIX_SENT))
            stopped.complete(writtenUntilRefused(send))
        }.also {
            assertEquals(
                ScopedRead.Broken(QuicFrameFailure.Oversized((PREFIXED + 2L).bytes, PREFIX_BOUND.toLong().bytes)).toString(),
                it,
            )
        }
        assertEquals<StreamWrite>(Gone.PeerStopped(QuicAbortCodes.Default.brokenFrame), stopped.getCompleted())
    }

    @Test
    fun aSizeDeclaredNearTheIntRangeIsBrokenOversizedFromItsHeadAlone() {
        for (declared in listOf(NEAR_2_30, Int.MAX_VALUE)) {
            withStream(serve = { receive -> receive.seam.read(Echoed, Echoed, MAX_FRAME.bytes) { it }.toString() }) { send ->
                write(send, Echoed.head(declared))
            }.also {
                assertEquals(
                    ScopedRead.Broken(QuicFrameFailure.Oversized(declared.toLong().bytes, MAX_FRAME.toLong().bytes)).toString(),
                    it,
                )
            }
        }
    }

    // What the QPACK instruction detector answered for the http3-codec fuzzer's crash input: a declared 3 GiB literal,
    // its size wrapped through an Int.
    @Test
    fun aSizeNoFrameCanHaveIsBrokenUnframedAndTheStreamIsStopped() {
        val stopped = CompletableDeferred<StreamWrite>()
        withStream(serve = { receive -> receive.seam.read(Echoed, Echoed, MAX_FRAME.bytes) { it }.toString() }) { send ->
            write(send, Echoed.head(WRAPPED))
            stopped.complete(writtenUntilRefused(send))
        }.also { assertEquals(ScopedRead.Broken(QuicFrameFailure.Unframed).toString(), it) }
        assertEquals<StreamWrite>(Gone.PeerStopped(QuicAbortCodes.Default.brokenFrame), stopped.getCompleted())
    }

    @Test
    fun aFrameLargerThanTheStreamsBufferArrivesWholeAndTheNextFrameAfterIt() {
        val largest = "w".repeat(LARGEST)
        withStream(serve = { receive -> ValueSendTests.framesOf(receive, LARGE_BOUND.bytes) }) { send ->
            write(send, Framed.bytesOf(largest) + Framed.bytesOf("after"), SendEnd.Finish)
        }.also { assertEquals(ValueSendTests.Frames(listOf(largest, "after"), ScopedRead.End.PeerFinished), it) }
    }

    @Test
    fun aFrameLargerThanOneReadHoldsArrivesWholeUnderTheCallersBound() {
        val large = "z".repeat(LARGE)
        withStream(serve = { receive -> receive.seam.read(Framed, LARGE_BOUND.bytes).toString() }) { send ->
            assertSame<StreamWrite>(StreamWrite.Written, send.seam.writeValue(large, Framed, SendEnd.Finish))
        }.also { assertEquals("Data($large)", it) }
    }

    @Test
    fun aBrokenFrameStopsTheStreamWithTheConnectionsOwnCode() {
        val own = QuicAbortCodes.Default.withBrokenFrame(OWN_CODE)
        val stopped = CompletableDeferred<StreamWrite>()
        withStream(options = coreTestOptions.withAbortCodes(own), serve = { receive ->
            receive.seam.read(Framed, SMALL_BOUND.bytes).toString()
        }) { send ->
            write(send, Framed.bytesOf("y".repeat(SMALL_BOUND)))
            stopped.complete(writtenUntilRefused(send))
        }
        assertEquals<StreamWrite>(Gone.PeerStopped(OWN_CODE), stopped.getCompleted())
    }

    @Test
    fun aStreamFinishedInsideAFrameIsBrokenTruncated() =
        withStream(serve = { receive -> receive.seam.read(Framed, MAX_FRAME.bytes).toString() }) { send ->
            write(send, Framed.bytesOf("hello").copyOfRange(0, CUT), SendEnd.Finish)
        }.let { assertEquals(ScopedRead.Broken(QuicFrameFailure.Truncated(CUT.toLong().bytes)).toString(), it) }

    @Test
    fun aFrameTheDecoderRefusesIsBrokenWithItsOwnException() {
        val own = IllegalStateException("the decoder's own")
        val refusing =
            object : Decoder<String> {
                override fun decode(
                    buffer: ReadBuffer,
                    context: DecodeContext,
                ): String = throw own
            }
        withStream(serve = { receive -> receive.seam.read(refusing, Framed, MAX_FRAME.bytes) { it }.toString() }) { send ->
            write(send, Framed.bytesOf("refused"))
        }.also { assertEquals(ScopedRead.Broken(QuicFrameFailure.Rejected(own)).toString(), it) }
    }

    /** The frame is decoded by the loop, for a read that waits: what a `TODO()` in the codec ends is that read, not the loop and all on it. */
    @Test
    fun anErrorOfTheDecoderBreaksItsStreamAndNotTheLoop() {
        val undone = NotImplementedError("decode this")
        val throwing =
            object : Decoder<String> {
                override fun decode(
                    buffer: ReadBuffer,
                    context: DecodeContext,
                ): String = throw undone
            }
        withStream(serve = { receive ->
            val first = receive.seam.read(Framed, MAX_FRAME.bytes).toString()
            first to receive.seam.read(throwing, Framed, MAX_FRAME.bytes) { it }.fold({ fail("decoded $it") }, { it })
        }) { send ->
            write(send, Framed.bytesOf("first"))
            // Past the link's delay: the second read waits when its frame comes.
            pause()
            write(send, Framed.bytesOf("second"))
        }.also { (first, second) ->
            assertEquals("Data(first)", first)
            val rejected = assertIs<QuicFrameFailure.Rejected>(assertIs<ScopedRead.Broken>(second).failure)
            assertSame<Throwable>(undone, rejected.rejection.asTheAppThrewIt())
        }
    }

    @Test
    fun aDecodedNullOrEndIsTheBlocksValueAndTheNextFrameFollows() {
        val nothing =
            object : Decoder<String?> {
                override fun decode(
                    buffer: ReadBuffer,
                    context: DecodeContext,
                ): String? = null
            }
        val anEnd =
            object : Decoder<ScopedRead.NoData> {
                override fun decode(
                    buffer: ReadBuffer,
                    context: DecodeContext,
                ): ScopedRead.NoData = ScopedRead.End.PeerFinished
            }
        withStream(serve = { receive ->
            listOf(
                receive.seam.read(nothing, Framed, MAX_FRAME.bytes) { it }.toString(),
                receive.seam.read(anEnd, Framed, MAX_FRAME.bytes) { it }.toString(),
                receive.seam.read(Framed, MAX_FRAME.bytes).toString(),
            )
        }) { send ->
            write(send, Framed.bytesOf("one") + Framed.bytesOf("two") + Framed.bytesOf("three"), SendEnd.Finish)
        }.also { assertEquals(listOf("Data(null)", "Data(PeerFinished)", "Data(three)"), it) }
    }

    /** Opens a stream, runs [client] on its sending direction, and answers what [serve] made of the server's side. */
    private fun <T> withStream(
        options: QuicClientOptions = coreTestOptions,
        serve: suspend (QuicReceiveStream) -> T,
        client: suspend VirtualPair.(QuicSendStream) -> Unit,
    ): T {
        val served = CompletableDeferred<T>()
        VirtualPair.with(options) { pair ->
            val accepted = pair.accept().public()
            val handling = launch { accepted.acceptEachStream { served.complete(serve(ValueSendTests.receiveOf(this))) } }
            val connection = pair.client.connection.public()
            val sending =
                launch {
                    val (send, _) = connection.open().getOrElse { fail("no stream was opened: $it") }
                    pair.client(send)
                }
            pair.runUntil { served.isCompleted && sending.isCompleted }
            val closing = launch { connection.close() }
            pair.runUntil { closing.isCompleted && handling.isCompleted }
        }
        return served.getCompleted()
    }

    private suspend fun write(
        send: QuicSendStream,
        content: ByteArray,
        end: SendEnd = SendEnd.More,
    ) = assertSame<StreamWrite>(StreamWrite.Written, send.seam.write(ValueSendTests.bytes(content), end))

    /** [PAUSE] of the pair's time. */
    private suspend fun VirtualPair.pause() = feedTimer.until(Nanos(clock.at.value + PAUSE.inWholeNanoseconds))

    private suspend fun VirtualPair.writtenUntilRefused(send: QuicSendStream): StreamWrite {
        while (true) {
            val written = send.seam.write(ValueSendTests.bytes(ByteArray(SMALL_BOUND)))
            if (written !== StreamWrite.Written) return written
            pause()
        }
    }

    /** A frame whose size is the four bytes at its start, taken as they are: what a framing that wraps a size answers. */
    private object Echoed : Decoder<String>, FrameDetector {
        private const val HEAD = 4

        fun head(size: Int): ByteArray = ByteArray(HEAD) { (size ushr (Byte.SIZE_BITS * (HEAD - 1 - it))).toByte() }

        override fun frameSize(
            stream: StreamProcessor,
            baseOffset: Int,
        ): FrameSize =
            if (stream.available() <
                baseOffset + HEAD
            ) {
                FrameSize.NeedsMoreData
            } else {
                stream.peekInt(baseOffset).let { size -> if (size < 0) FrameSize.Unframed else FrameSize.declared(0, size.toLong()) }
            }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): String = "${buffer.remaining()} bytes"
    }

    private companion object {
        const val MAX_FRAME = ValueSendTests.MAX_FRAME
        const val SMALL_BOUND = 100
        const val CUT = 3
        const val PREFIXED = 60_000
        const val PREFIX_BOUND = 50_000
        const val PREFIX_SENT = 5
        const val LARGEST = 65_535
        const val LARGE_BOUND = 1_048_576
        const val LARGE = 40_000
        val OWN_CODE = QuicAppErrorCode(0x77)
        val PAUSE = 100.milliseconds
        const val NEAR_2_30 = (1 shl 30) + 135
        const val WRAPPED = -1_073_741_689
    }
}
