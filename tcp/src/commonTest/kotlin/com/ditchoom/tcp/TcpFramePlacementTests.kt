@file:OptIn(
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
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
import com.ditchoom.io.Clocks
import com.ditchoom.io.decode.DeclaresDecodeCost
import com.ditchoom.io.decode.DecodeCost
import com.ditchoom.io.decode.DecodeDemotions
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/** A message: its id and the size of its payload; on the wire a 4-byte total, a 4-byte id, then the payload. */
private class Blob(
    val id: Int,
    val payload: Int,
)

/**
 * The clock the link measures a decode on, moved only by the decode: [BlobCodec] advances it by what the test says its decode "took", so
 * whether a decode overran its class is the test's to set and not the machine's speed. Waits sleep the real time they ask for.
 */
private class DecodeTimes : Clock {
    private val at = AtomicLong(0L)

    fun advance(by: Long): Long = at.addAndFetch(by)

    override fun now(): Nanos = Nanos(at.load())

    override suspend fun sleepUntil(time: Nanos) {
        val wait = time.raw - at.load()
        if (wait > 0) delay(wait.nanoseconds)
    }
}

private class BlobCodec(
    override val wireSize: WireSize,
    override val decodeCost: DecodeCost,
    private val times: DecodeTimes? = null,
    private val decodeTook: Long = 0L,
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
        times?.advance(decodeTook)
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
        times: DecodeTimes,
    ): List<Int> {
        val config = TransportConfig.Default.leaked().withClocks(Clocks(times, kotlin.time.Clock.System))
        val server = PlatformTcpListener.allocate(config)
        val accepted = CompletableDeferred<TcpConnection>()
        val flow = server.bindLoopback()
        val serving =
            Dispatchers.Default.let {
                kotlinx.coroutines.CoroutineScope(it).launch { flow.collect { accepted.complete(it.asTestConnection()) } }
            }
        val client = TcpConnection.allocate(config)
        client.open(Dial(LOOPBACK_V4, server.port()))
        val served = withTimeout(10.seconds) { accepted.await() }
        try {
            val ids = ArrayList<Int>()
            val reader =
                kotlinx.coroutines.CoroutineScope(Dispatchers.Default).async {
                    repeat(sends.size) {
                        served
                            .read(codec) { blob: Blob -> ids += blob.id }
                            .orReturn { error("receive failed: $it") }
                    }
                }
            // The reader parks on its first receive before the first frame is sent.
            delay(200.milliseconds)
            for (blob in sends) {
                client.write(blob, codec).fold({ }, { error("send failed: $it") })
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
            served.closeInBackground()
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

    /** What one decode "took" on the link's clock: far over its class's estimate (an overrun), or no time at all. */
    private companion object {
        const val OVERRUN_NANOS = 1_000_000L
        const val QUICK_NANOS = 0L
    }

    private fun Placed.assertFramesDecodedOnTheirOwnThreadOrNot(
        arrivalsOnTheirOwnThread: Long,
        byReaderThere: Long,
        byReaderElsewhere: Long,
    ) {
        assertEquals(if (framesArriveOnAThreadOfTheirOwn) arrivalsOnTheirOwnThread else 0L, atArrival, "frames decoded where they arrived")
        assertEquals(if (framesArriveOnAThreadOfTheirOwn) byReaderThere else byReaderElsewhere, byReader, "frames decoded by the reader")
    }

    @Test
    fun aSmallFrameIsDecodedWhereItArrivedALargeOneByTheReaderAndTheOrderIsTheSenders() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val placed = Placed()
            val times = DecodeTimes()
            val codec = BlobCodec(WireSize.atLeast(8.bytes), DecodeCost.Transform, times, QUICK_NANOS)
            val ids = exchange(codec, listOf(Blob(1, 56), Blob(2, 64 * 1024), Blob(3, 56), Blob(4, 120)), placed, times)
            assertEquals(listOf(1, 2, 3, 4), ids)
            // The 64 KiB Transform frame is the reader's; the three small ones are the transport's thread's, none decoded twice.
            placed.assertFramesDecodedOnTheirOwnThreadOrNot(3L, 1L, 4L)
            assertEquals(0L, placed.overran, "no decode overran its class: the clock did not move")
            assertEquals(0L, placed.demoted)
        }

    @Test
    fun threeSmallFramesThatEachOverranTheirClassMakeTheDecoderTheReadersAndTheOrderIsStillTheSenders() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val placed = Placed()
            val times = DecodeTimes()
            val codec = BlobCodec(WireSize.atLeast(8.bytes), DecodeCost.Transform, times, OVERRUN_NANOS)
            val ids = exchange(codec, listOf(Blob(1, 56), Blob(2, 64 * 1024), Blob(3, 56), Blob(4, 120)), placed, times)
            assertEquals(listOf(1, 2, 3, 4), ids)
            placed.assertFramesDecodedOnTheirOwnThreadOrNot(3L, 1L, 4L)
            if (framesArriveOnAThreadOfTheirOwn) {
                assertEquals(3L, placed.overran, "each of the three loop decodes overran")
                assertEquals(1L, placed.demoted, "the third in a row took the decoder back")
            } else {
                assertEquals(0L, placed.overran, "nothing is decoded where it arrived")
                assertEquals(0L, placed.demoted)
            }
            assertEquals(0L, placed.restored, "four frames end before the first probe")
        }

    @Test
    fun aCodecOfOneSmallExactSizeIsDecodedWhereItArrivedWhileItsDecodesAreQuick() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val placed = Placed()
            val times = DecodeTimes()
            val codec = BlobCodec(WireSize.exact(64.bytes), DecodeCost.Parse, times, QUICK_NANOS)
            val ids = exchange(codec, (1..5).map { Blob(it, 56) }, placed, times)
            assertEquals((1..5).toList(), ids)
            placed.assertFramesDecodedOnTheirOwnThreadOrNot(5L, 0L, 5L)
            assertEquals(0L, placed.overran)
            assertEquals(0L, placed.demoted)
        }

    @Test
    fun aCodecOfOneSmallExactSizeIsTheReadersAfterThreeOverrunsAndAFifthFrameIsTooEarlyToProbeIt() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val placed = Placed()
            val times = DecodeTimes()
            val codec = BlobCodec(WireSize.exact(64.bytes), DecodeCost.Parse, times, OVERRUN_NANOS)
            val ids = exchange(codec, (1..5).map { Blob(it, 56) }, placed, times)
            assertEquals((1..5).toList(), ids)
            // DecodeDemotions: the first probe is FIRST_REPROBE_FRAMES frames on the reader away; two frames are not.
            placed.assertFramesDecodedOnTheirOwnThreadOrNot(DecodeDemotions.STRIKES_TO_DEMOTE.toLong(), 2L, 5L)
            if (framesArriveOnAThreadOfTheirOwn) {
                assertEquals(DecodeDemotions.STRIKES_TO_DEMOTE.toLong(), placed.overran)
                assertEquals(1L, placed.demoted, "one decoder, demoted once")
            }
            assertEquals(0L, placed.restored)
        }
}
