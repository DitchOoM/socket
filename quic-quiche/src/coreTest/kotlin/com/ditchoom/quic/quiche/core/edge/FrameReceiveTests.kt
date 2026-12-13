@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.quic.Gone
import com.ditchoom.quic.QuicAbortCodes
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicFrameFailure
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicReadSeam
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.readKeeping
import com.ditchoom.quic.receive
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.fail

/**
 * `receive(decoder, framing)` takes whole frames from a stream's kept bytes: a frame that arrives in pieces is decoded
 * once whole, a read of bytes takes its turn after a frame, and a frame that can never be read is a typed refusal.
 */
class FrameReceiveTests {
    private val loops = LoopSet(1, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aFrameInPiecesIsReceivedWholeAndAReadOfBytesTakesItsTurn() {
        val first = Framed.bytesOf("a frame that arrives in two writes")
        val half = first.size / 2
        withStream(serve = { receive ->
            val a = receive.seam.receive(Framed, MAX_FRAME.bytes).getOrElse { fail("no first frame: $it") }
            val b = receive.seam.receive(Framed, MAX_FRAME.bytes).getOrElse { fail("no second frame: $it") }
            val tail = receive.seam.readKeeping { bytes -> ByteArray(bytes.remaining()) { bytes.readByte() }.decodeToString() }
            listOf(a, b, tail.getOrElse { fail("no tail: $it") }, receive.seam.receive(Framed, MAX_FRAME.bytes).toString())
        }) { send ->
            write(send, first.copyOfRange(0, half))
            delay(PAUSE)
            write(send, first.copyOfRange(half, first.size) + Framed.bytesOf("second") + "tail".encodeToByteArray(), SendEnd.Finish)
        }.also { assertEquals(listOf("a frame that arrives in two writes", "second", "tail", "PeerFinished"), it) }
    }

    @Test
    fun aFrameOverTheBoundIsBrokenOversizedAndTheStreamIsStopped() {
        val stopped = CompletableDeferred<StreamWrite>()
        withStream(serve = { receive -> receive.seam.receive(Framed, SMALL_BOUND.bytes).toString() }) { send ->
            write(send, Framed.bytesOf("y".repeat(SMALL_BOUND)))
            stopped.complete(withTimeout(ValueSendTests.WAIT) { writtenUntilRefused(send) })
        }.also {
            assertEquals(
                ScopedRead.Broken(QuicFrameFailure.Oversized((SMALL_BOUND + 2L).bytes, SMALL_BOUND.toLong().bytes)).toString(),
                it,
            )
        }
        assertEquals<StreamWrite>(Gone.PeerStopped(QuicAbortCodes().brokenFrame), stopped.getCompleted())
    }

    @Test
    fun theMostAStreamHoldsForOneFrameIsWhatItsReadsCanAskFor() = assertEquals(QuicReadSeam.MAX_FRAME_BYTES, ReadWant.FRAME_MAX_BYTES)

    @Test
    fun aBoundOverWhatAStreamHoldsForOneFrameIsRefusedNotCapped() {
        val over = QuicReadSeam.MAX_FRAME_BYTES + 1
        val stopped = CompletableDeferred<StreamWrite>()
        withStream(serve = { receive -> receive.seam.receive(Framed, over.bytes).toString() }) { send ->
            write(send, Framed.bytesOf("small"))
            stopped.complete(withTimeout(ValueSendTests.WAIT) { writtenUntilRefused(send) })
        }.also {
            assertEquals(
                ScopedRead
                    .Broken(
                        QuicFrameFailure.BoundOutOfRange(over.toLong().bytes, QuicReadSeam.MAX_FRAME_BYTES.toLong().bytes),
                    ).toString(),
                it,
            )
        }
        assertEquals<StreamWrite>(Gone.PeerStopped(QuicAbortCodes().brokenFrame), stopped.getCompleted())
    }

    @Test
    fun aLengthPrefixOverTheCallersBoundIsBrokenFromThePrefixAlone() {
        val stopped = CompletableDeferred<StreamWrite>()
        val declared = Framed.bytesOf("p".repeat(PREFIXED))
        withStream(serve = { receive -> receive.seam.receive(Framed, PREFIX_BOUND.bytes).toString() }) { send ->
            write(send, declared.copyOfRange(0, PREFIX_SENT))
            stopped.complete(withTimeout(ValueSendTests.WAIT) { writtenUntilRefused(send) })
        }.also {
            assertEquals(
                ScopedRead.Broken(QuicFrameFailure.Oversized((PREFIXED + 2L).bytes, PREFIX_BOUND.toLong().bytes)).toString(),
                it,
            )
        }
        assertEquals<StreamWrite>(Gone.PeerStopped(QuicAbortCodes().brokenFrame), stopped.getCompleted())
    }

    @Test
    fun aSizeDeclaredNearTheIntRangeIsBrokenOversizedFromItsHeadAlone() {
        for (declared in listOf(NEAR_2_30, Int.MAX_VALUE)) {
            withStream(serve = { receive -> receive.seam.receive(Echoed, Echoed, MAX_FRAME.bytes) { it }.toString() }) { send ->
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
        withStream(serve = { receive -> receive.seam.receive(Echoed, Echoed, MAX_FRAME.bytes) { it }.toString() }) { send ->
            write(send, Echoed.head(WRAPPED))
            stopped.complete(withTimeout(ValueSendTests.WAIT) { writtenUntilRefused(send) })
        }.also { assertEquals(ScopedRead.Broken(QuicFrameFailure.Unframed).toString(), it) }
        assertEquals<StreamWrite>(Gone.PeerStopped(QuicAbortCodes().brokenFrame), stopped.getCompleted())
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
        withStream(serve = { receive -> receive.seam.receive(Framed, LARGE_BOUND.bytes).toString() }) { send ->
            assertSame<StreamWrite>(StreamWrite.Written, send.seam.writeValue(large, Framed, SendEnd.Finish))
        }.also { assertEquals("Data($large)", it) }
    }

    @Test
    fun aBrokenFrameStopsTheStreamWithTheConnectionsOwnCode() {
        val own = QuicAbortCodes(brokenFrame = OWN_CODE)
        val stopped = CompletableDeferred<StreamWrite>()
        withStream(options = coreTestOptions.copy(abortCodes = own), serve = { receive ->
            receive.seam.receive(Framed, SMALL_BOUND.bytes).toString()
        }) { send ->
            write(send, Framed.bytesOf("y".repeat(SMALL_BOUND)))
            stopped.complete(withTimeout(ValueSendTests.WAIT) { writtenUntilRefused(send) })
        }
        assertEquals<StreamWrite>(Gone.PeerStopped(OWN_CODE), stopped.getCompleted())
    }

    @Test
    fun aStreamFinishedInsideAFrameIsBrokenTruncated() =
        withStream(serve = { receive -> receive.seam.receive(Framed, MAX_FRAME.bytes).toString() }) { send ->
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
        withStream(serve = { receive -> receive.seam.receive(refusing, Framed, MAX_FRAME.bytes) { it }.toString() }) { send ->
            write(send, Framed.bytesOf("refused"))
        }.also { assertEquals(ScopedRead.Broken(QuicFrameFailure.Rejected(own)).toString(), it) }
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
                receive.seam.receive(nothing, Framed, MAX_FRAME.bytes) { it }.toString(),
                receive.seam.receive(anEnd, Framed, MAX_FRAME.bytes) { it }.toString(),
                receive.seam.receive(Framed, MAX_FRAME.bytes).toString(),
            )
        }) { send ->
            write(send, Framed.bytesOf("one") + Framed.bytesOf("two") + Framed.bytesOf("three"), SendEnd.Finish)
        }.also { assertEquals(listOf("Data(null)", "Data(PeerFinished)", "Data(three)"), it) }
    }

    /** Opens a stream, runs [client] on its sending direction, and answers what [serve] made of the server's side. */
    private fun <T> withStream(
        options: QuicOptions = coreTestOptions,
        serve: suspend (QuicReceiveStream) -> T,
        client: suspend (QuicSendStream) -> Unit,
    ): T {
        val served = CompletableDeferred<T>()
        recordedBlocking {
            withCoreServer(options = options, onConnection = { core ->
                core.public().handleStreams { served.complete(serve(ValueSendTests.receiveOf(this))) }
            }) { server ->
                val connection = connect(server.port)
                val (send, _) = connection.openStream().getOrElse { fail("no stream was opened: $it") }
                client(send)
                withTimeout(ValueSendTests.WAIT) { served.await() }
                connection.close()
            }
        }
        return served.getCompleted()
    }

    private suspend fun write(
        send: QuicSendStream,
        content: ByteArray,
        end: SendEnd = SendEnd.More,
    ) = assertSame<StreamWrite>(StreamWrite.Written, send.seam.write(ValueSendTests.bytes(content), end))

    private suspend fun writtenUntilRefused(send: QuicSendStream): StreamWrite {
        while (true) {
            val written = send.seam.write(ValueSendTests.bytes(ByteArray(SMALL_BOUND)))
            if (written !== StreamWrite.Written) return written
            delay(PAUSE)
        }
    }

    private suspend fun connect(port: Int): QuicConnection = connectCore(port, loops = loops).connection.public()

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
        const val PAUSE = 100L
        const val NEAR_2_30 = (1 shl 30) + 135
        const val WRAPPED = -1_073_741_689
    }
}
