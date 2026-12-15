@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.decode.DeclaresDecodeCost
import com.ditchoom.io.decode.DecodeCost
import com.ditchoom.io.decode.DecodeDemotions
import com.ditchoom.io.receive
import com.ditchoom.io.send
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.ClientSocket
import com.ditchoom.transport.ServerSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A message: its id and the size of its payload; on the wire a 4-byte total, a 4-byte id, then the payload. */
private class Blob(
    val id: Int,
    val payload: Int,
)

private class BlobCodec(
    override val wireSize: WireSize,
    override val decodeCost: DecodeCost,
) : Codec<Blob>,
    FrameDetector,
    DeclaresDecodeCost {
    override fun encode(
        buffer: WriteBuffer,
        value: Blob,
        context: EncodeContext,
    ) {
        buffer.writeInt(HEADER + value.payload)
        buffer.writeInt(value.id)
        repeat(value.payload) { buffer.writeByte(0) }
    }

    override fun wireSize(
        value: Blob,
        context: EncodeContext,
    ): WireSize = WireSize.exact((HEADER + value.payload).bytes)

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): Blob {
        val total = buffer.readInt()
        val id = buffer.readInt()
        buffer.position(buffer.position() + total - HEADER)
        return Blob(id, total - HEADER)
    }

    override fun frameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): FrameSize =
        if (stream.available() < baseOffset + 4) FrameSize.NeedsMoreData else FrameSize.declared(0, stream.peekInt(baseOffset).toLong())

    companion object {
        const val HEADER = 8
    }
}

/**
 * Where a TCP receive's frame is decoded: a small whole frame on the loop's thread, in the pass that read it, a large one by the
 * reader; the stream's order is the sender's across both.
 */
class TcpFramePlacementTests {
    private suspend fun exchange(
        codec: BlobCodec,
        sends: List<Blob>,
        placed: Placed,
    ): List<Int> {
        val server = ServerSocket.allocate()
        val accepted = CompletableDeferred<ClientSocket>()
        val flow = server.bindLoopback()
        val serving = Dispatchers.Default.let { kotlinx.coroutines.CoroutineScope(it).launch { flow.collect { accepted.complete(it) } } }
        val client = ClientSocket.allocate()
        client.open(server.port(), LOOPBACK_V4)
        val served = withTimeout(10.seconds) { accepted.await() }
        try {
            val ids = ArrayList<Int>()
            val reader =
                kotlinx.coroutines.CoroutineScope(Dispatchers.Default).async {
                    repeat(sends.size) {
                        served
                            .receive(codec) { blob: Blob -> ids += blob.id }
                            .orReturn { error("receive failed: $it") }
                    }
                }
            // The reader parks on its first receive before the first frame is sent.
            delay(200.milliseconds)
            for (blob in sends) {
                client.send(blob, codec).fold({ }, { error("send failed: $it") })
                // The reader parks again before the next frame arrives, so the thread that reads it is the transport's.
                delay(100.milliseconds)
            }
            withTimeout(20.seconds) { reader.await() }
            val reads = served.scopedReads as ChunkedReads
            placed.overran = reads.arrivalDecodesOverran
            placed.atArrival = reads.framesDecodedAtArrival
            placed.byReader = reads.framesDecodedByReader
            placed.demoted = reads.decodersDemoted
            placed.restored = reads.decodersRestored
            return ids
        } finally {
            client.close()
            served.close()
            server.close()
            serving.cancel()
        }
    }

    /** What the served side's link counted: frames decoded where they arrived, and by the reader. */
    private class Placed {
        var atArrival = 0L
        var byReader = 0L
        var demoted = 0L
        var restored = 0L
        var overran = 0L
    }

    @Test
    fun aSmallFrameIsDecodedWhereItArrivedALargeOneByTheReaderAndTheOrderIsTheSenders() =
        runTestNoTimeSkipping {
            val placed = Placed()
            val codec = BlobCodec(WireSize.atLeast(8.bytes), DecodeCost.Transform)
            val ids = exchange(codec, listOf(Blob(1, 56), Blob(2, 64 * 1024), Blob(3, 56), Blob(4, 120)), placed)
            assertEquals(listOf(1, 2, 3, 4), ids)
            // The 64 KiB Transform frame is the reader's; the three small ones are the transport's thread's, none decoded twice.
            assertEquals(if (framesArriveOnAThreadOfTheirOwn) 3L else 0L, placed.atArrival, "frames decoded where they arrived")
            assertEquals(if (framesArriveOnAThreadOfTheirOwn) 1L else 4L, placed.byReader, "frames decoded by the reader")
            assertEquals(0L, placed.demoted)
        }

    @Test
    fun aCodecOfOneSmallExactSizeIsAlwaysDecodedWhereItArrived() =
        runTestNoTimeSkipping {
            val placed = Placed()
            val codec = BlobCodec(WireSize.exact(64.bytes), DecodeCost.Parse)
            val ids = exchange(codec, (1..5).map { Blob(it, 56) }, placed)
            assertEquals((1..5).toList(), ids)
            assertEquals(5L, placed.atArrival + placed.byReader, "every frame decoded exactly once")
            if (!framesArriveOnAThreadOfTheirOwn) {
                assertEquals(0L, placed.atArrival, "frames decoded where they arrived")
            } else if (placed.demoted == 0L) {
                assertEquals(5L, placed.atArrival, "frames decoded where they arrived")
            } else {
                // The rule, not a device's speed: a cold decoder on a slow emulator may overrun its class three times in a row and is the
                // reader's until a probe (DecodeDemotions: one frame on the loop after FIRST_REPROBE_FRAMES on the reader) finds it fast again; five
                // frames never reach the first probe, so it is not restored here, and the frames before the demotion were all decoded where they arrived.
                assertEquals(1L, placed.demoted, "one decoder, demoted once")
                assertEquals(0L, placed.restored, "five frames end before the first probe")
                assertTrue(placed.overran >= DecodeDemotions.STRIKES_TO_DEMOTE, "a demotion follows recorded overruns: ${placed.overran}")
                assertTrue(
                    placed.atArrival >= DecodeDemotions.STRIKES_TO_DEMOTE,
                    "the strikes were decoded where they arrived: ${placed.atArrival}",
                )
            }
        }
}
