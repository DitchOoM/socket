@file:OptIn(
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.io.Clocks
import com.ditchoom.io.decode.DeclaresDecodeCost
import com.ditchoom.io.decode.DecodeCost
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.read
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.trace.BlockedLoop
import com.ditchoom.trace.FlightEvidence
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val realClock = RealClock(RealTime.ToConvert)

/**
 * The clock a served connection measures a decode on, moved only by the decode: the codec advances it by what the test says its
 * decode "took", so whether a decode overran its class is the test's to set, not the machine's speed.
 */
private class DecodeTimes : Clock {
    private val at = AtomicLong(0L)

    fun advance(by: Long): Long = at.addAndFetch(by)

    override fun now(): Nanos = Nanos(at.load())

    override suspend fun sleepUntil(time: Nanos) {
        val wait = time.raw - at.load()
        if (wait > 0) delay(wait.nanoseconds)
    }

    fun clocks(): Clocks = Clocks(this, kotlin.time.Clock.System)
}

/** A message: its id and the size of its payload; on the wire a 4-byte total, a 4-byte id, then the payload. */
private class Msg(
    val id: Int,
    val payload: Int,
)

/**
 * A codec that frames by its 4-byte total. What it claims ([range], [decodeCost]) and what its decode does ([onDecode]) are the
 * test's to set, so the placement rule and the watchdog can be driven apart.
 */
private class MsgCodec(
    override val wireSize: WireSize,
    override val decodeCost: DecodeCost = DecodeCost.Parse,
    private val onDecode: (Msg) -> Unit = {},
) : Codec<Msg>,
    FrameDetector,
    DeclaresDecodeCost {
    override fun encode(
        buffer: WriteBuffer,
        value: Msg,
        context: EncodeContext,
    ) {
        buffer.writeInt(HEADER + value.payload)
        buffer.writeInt(value.id)
        repeat(value.payload) { buffer.writeByte(0) }
    }

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): Msg {
        val total = buffer.readInt()
        val id = buffer.readInt()
        buffer.position(buffer.position() + total - HEADER)
        return Msg(id, total - HEADER).also(onDecode)
    }

    override fun frameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): FrameSize =
        if (stream.available() < baseOffset + 4) {
            FrameSize.NeedsMoreData
        } else {
            FrameSize.declared(0, stream.peekInt(baseOffset).toLong())
        }

    companion object {
        const val HEADER = 8
    }
}

/**
 * Where a received frame is decoded: a small exact frame inside the connection in the pass that read it, a large or
 * open-ended one by the reader on a worker; the order of a stream's frames is its sender's across both; a codec that claims
 * small and decodes slowly is reported.
 */
class CoreDecodePlacementTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aSmallExactFrameIsDecodedInsideTheConnectionNotByTheReader() =
        smallFramesDecodedInside(readerLag = Duration.ZERO, decodeTook = QUICK_NANOS)

    /**
     * The reader takes its time between frames, as a loaded emulator's handler thread does (run 49480255916, API 29: 3 of 6 inside
     * after a fixed 20 ms wait): the sender waits for the reader to be about to park, never for a clock.
     */
    @Test
    fun aSlowReaderIsWaitedForNotGuessedAt() = smallFramesDecodedInside(readerLag = 150.milliseconds, decodeTook = QUICK_NANOS)

    /** Every decode "takes" far over its class: the third in a row is the last the loop makes (run 49568397947 asserted a device's speed). */
    @Test
    fun aDecoderWhoseDecodesOverranThreeTimesRunningIsTheReadersFromTheFourthFrame() =
        smallFramesDecodedInside(readerLag = Duration.ZERO, decodeTook = OVERRUN_NANOS)

    private fun smallFramesDecodedInside(
        readerLag: Duration,
        decodeTook: Long,
    ) = recordedBlocking {
        val times = DecodeTimes()
        val codec = MsgCodec(WireSize.exact(64.bytes)) { times.advance(decodeTook) }
        lateinit var served: CoreConnection
        val done = CompletableDeferred<Unit>()
        val aboutToPark = Channel<Unit>(Channel.UNLIMITED)
        withCoreServer(realClock, config = ServerConfig(clocks = times.clocks()), onConnection = { core ->
            served = core
            core.public().acceptEachStream {
                val stream = this as QuicStream
                repeat(ROUNDS) {
                    kotlinx.coroutines.delay(readerLag)
                    // The handler runs when the first frame arrives, so the first frame is not waited for.
                    if (it > 0) aboutToPark.send(Unit)
                    stream.receive.seam
                        .read(codec, codec, MAX) { it }
                        .getOrElse { error("no frame") }
                }
                done.complete(Unit)
                stream.send.closeWrite()
            }
        }) { server ->
            val client = connect(server.port)
            val (send, _) = client.open().getOrElse { error("no stream") }
            repeat(ROUNDS) {
                if (it > 0) withTimeout(WAIT) { aboutToPark.receive() }
                // The reader is a few instructions from parked; this is the time it takes to park, not to be scheduled.
                kotlinx.coroutines.delay(20.milliseconds)
                assertIs<StreamWrite.Written>(send.seam.writeAndFree(frame(it, 56)))
            }
            withTimeout(WAIT) { done.await() }
            val inside = served.counts.framesDecodedInside
            if (decodeTook == QUICK_NANOS) {
                assertEquals(0L, served.counts.decodeOverruns, "no decode overran: the clock did not move")
                assertEquals(0L, served.counts.decodersDemoted)
                assertTrue(inside >= ROUNDS - 1, "inside $inside")
            } else {
                assertEquals(3L, served.counts.decodeOverruns, "three loop decodes, each overran")
                assertEquals(1L, served.counts.decodersDemoted, "one decoder, demoted once")
                assertEquals(0L, served.counts.decodersRestored, "the rounds end before the first probe")
                assertEquals(3L, inside, "the fourth frame on is the reader's")
            }
            client.close()
        }
    }

    @Test
    fun aLargeFrameOfACostlyClassIsLeftToTheReader() =
        recordedBlocking {
            val codec = MsgCodec(WireSize.atLeast(8.bytes), DecodeCost.Transform)
            lateinit var served: CoreConnection
            val done = CompletableDeferred<Unit>()
            withCoreServer(realClock, onConnection = { core ->
                served = core
                core.public().acceptEachStream {
                    val stream = this as QuicStream
                    stream.receive.seam
                        .read(codec, codec, MAX) { it }
                        .getOrElse { error("no frame") }
                    done.complete(Unit)
                }
            }) { server ->
                val client = connect(server.port)
                val (send, _) = client.open().getOrElse { error("no stream") }
                // 8 KiB at the Transform rate is over the loop's turn.
                assertIs<StreamWrite.Written>(send.seam.writeAndFree(frame(1, 8 * 1024)))
                withTimeout(WAIT) { done.await() }
                assertEquals(0L, served.counts.framesDecodedInside, "a frame over the turn is not decoded inside")
                assertEquals(1L, served.counts.framesDecodedByReader)
                client.close()
            }
        }

    @Test
    fun framesOfMixedPlacementArriveInTheOrderTheyWereSent() =
        recordedBlocking {
            val seen = ArrayList<Int>()
            val release = CompletableDeferred<Unit>()
            val entered = CompletableDeferred<Unit>()
            val codec =
                MsgCodec(WireSize.atLeast(8.bytes), DecodeCost.Transform) { msg ->
                    seen += msg.id
                    // The large frame's decode, on the reader, is held until the frames behind it have all arrived.
                    if (msg.payload > 4096) {
                        entered.complete(Unit)
                        waitFor(release)
                    }
                }
            val done = CompletableDeferred<List<Int>>()
            withCoreServer(realClock, onConnection = { core ->
                core.public().acceptEachStream {
                    val stream = this as QuicStream
                    val got = ArrayList<Int>()
                    repeat(4) {
                        got.add(
                            stream.receive.seam
                                .read(codec, codec, MAX) { m: Msg -> m.id }
                                .getOrElse { error("no frame") },
                        )
                    }
                    done.complete(got)
                }
            }) { server ->
                val client = connect(server.port)
                val (send, _) = client.open().getOrElse { error("no stream") }
                assertIs<StreamWrite.Written>(send.seam.writeAndFree(frame(0, 16)))
                assertIs<StreamWrite.Written>(send.seam.writeAndFree(frame(1, 8 * 1024)))
                withTimeout(WAIT) { entered.await() }
                // The reader is inside the large frame's decode: these two arrive while it is.
                assertIs<StreamWrite.Written>(send.seam.writeAndFree(frame(2, 16)))
                assertIs<StreamWrite.Written>(send.seam.writeAndFree(frame(3, 16)))
                kotlinx.coroutines.delay(100.milliseconds)
                release.complete(Unit)
                assertEquals(listOf(0, 1, 2, 3), withTimeout(WAIT) { done.await() })
                assertEquals(listOf(0, 1, 2, 3), seen)
                client.close()
            }
        }

    @Test
    fun aCodecThatClaimsSmallAndDecodesSlowlyIsReportedByTheWatchdog() =
        recordedBlocking {
            val codec =
                MsgCodec(WireSize.exact(16.bytes)) { spin(150.milliseconds) }
            lateinit var served: CoreConnection
            val done = CompletableDeferred<Unit>()
            withCoreServer(realClock, onConnection = { core ->
                served = core
                core.public().acceptEachStream {
                    val stream = this as QuicStream
                    repeat(2) {
                        stream.receive.seam
                            .read(codec, codec, MAX) { it }
                            .getOrElse { error("no frame") }
                    }
                    done.complete(Unit)
                }
            }) { server ->
                val client = connect(server.port)
                val (send, _) = client.open().getOrElse { error("no stream") }
                assertIs<StreamWrite.Written>(send.seam.writeAndFree(frame(1, 8)))
                kotlinx.coroutines.delay(300.milliseconds)
                assertIs<StreamWrite.Written>(send.seam.writeAndFree(frame(2, 8)))
                withTimeout(WAIT) { done.await() }
                assertTrue(served.counts.decodeOverruns >= 1, "overruns ${served.counts.decodeOverruns}")
                val blocked = FlightEvidence.kept().filterIsInstance<BlockedLoop>()
                assertTrue(blocked.any { "16-byte frame" in it.code && it.held >= 100.milliseconds }, "$blocked")
                client.close()
            }
        }

    @Test
    fun aCodecThatOverrunsThreeTimesRunningIsTakenBackByTheReaderAsTcpDoes() =
        recordedBlocking {
            val codec = MsgCodec(WireSize.exact(16.bytes)) { spin(5.milliseconds) }
            lateinit var served: CoreConnection
            val done = CompletableDeferred<Unit>()
            withCoreServer(realClock, onConnection = { core ->
                served = core
                core.public().acceptEachStream {
                    val stream = this as QuicStream
                    repeat(5) {
                        stream.receive.seam
                            .read(codec, codec, MAX) { it }
                            .getOrElse { error("no frame") }
                    }
                    done.complete(Unit)
                }
            }) { server ->
                val client = connect(server.port)
                val (send, _) = client.open().getOrElse { error("no stream") }
                for (id in 1..5) {
                    assertIs<StreamWrite.Written>(send.seam.writeAndFree(frame(id, 8)))
                    // The reader parks again before the next frame arrives, so each is offered to the loop.
                    kotlinx.coroutines.delay(300.milliseconds)
                }
                withTimeout(WAIT) { done.await() }
                assertEquals(3L, served.counts.decodeOverruns, "the loop decoded three frames and overran each")
                assertEquals(1L, served.counts.decodersDemoted)
                assertEquals(3L, served.counts.framesDecodedInside, "the fourth and fifth frames are the reader's")
                assertTrue(served.counts.framesDecodedByReader >= 2, "by the reader ${served.counts.framesDecodedByReader}")
                client.close()
            }
        }

    private fun spin(time: kotlin.time.Duration) {
        val since = TimeSource.Monotonic.markNow()
        while (since.elapsedNow() < time) Unit
    }

    private fun waitFor(release: CompletableDeferred<Unit>) {
        val since = TimeSource.Monotonic.markNow()
        while (!release.isCompleted && since.elapsedNow() < WAIT) Unit
    }

    private fun frame(
        id: Int,
        payload: Int,
    ): ReadBuffer =
        BufferPool.io.allocate((MsgCodec.HEADER + payload).bytes).apply {
            writeInt(MsgCodec.HEADER + payload)
            writeInt(id)
            repeat(payload) { writeByte(0) }
            resetForRead()
        }

    private suspend fun connect(port: Int): QuicConnection = connectCore(realClock, port, loops = loops).connection.public()

    private companion object {
        val MAX: ByteCount = 64.bytes * 1024
        val WAIT = 20.seconds
        const val ROUNDS = 6
        const val QUICK_NANOS = 0L
        const val OVERRUN_NANOS = 1_000_000L
    }
}
