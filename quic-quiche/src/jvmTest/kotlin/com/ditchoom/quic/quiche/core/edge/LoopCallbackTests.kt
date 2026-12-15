package com.ditchoom.quic.quiche.core.edge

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
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.SizedEncoder
import com.ditchoom.quic.StreamReceive
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.readEach
import com.ditchoom.quic.receiveFrames
import com.ditchoom.testkit.flight.LoopAllocationError
import com.ditchoom.testkit.flight.failOnLoopAllocation
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.trace.CallbackAllocated
import com.ditchoom.trace.FlightEvidence
import com.ditchoom.trace.LoopCallbackWatch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** One 8-byte field. The view is one object a codec reuses: a borrowed view, valid for the callback. */
private class PingView {
    var n = 0L
}

/** A 4-byte total, then the field; it decodes to a reused view, so decoding allocates nothing. */
private open class PingCodec :
    Codec<PingView>,
    SizedEncoder<PingView>,
    FrameDetector {
    private val view = PingView()
    override val wireSize: WireSize = WireSize.exact(12.bytes)

    // A send reads the stated size as a plain Int: no WireSize is built per send.
    override fun encodedBytes(
        value: PingView,
        context: EncodeContext,
    ): Int = 12

    override fun wireSize(
        value: PingView,
        context: EncodeContext,
    ): WireSize = super<SizedEncoder>.wireSize(value, context)

    override fun encode(
        buffer: WriteBuffer,
        value: PingView,
        context: EncodeContext,
    ) {
        buffer.writeInt(12)
        buffer.writeLong(value.n)
    }

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): PingView {
        buffer.readInt()
        view.n = buffer.readLong()
        return view
    }

    override fun frameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): FrameSize =
        if (stream.available() < baseOffset + 4) FrameSize.NeedsMoreData else FrameSize.declared(0, stream.peekInt(baseOffset).toLong())
}

/** The same codec as a [ViewCodec]: its decode yields a view of what it was given, so it may run on the loop. */
private class PingViewCodec :
    PingCodec(),
    ViewCodec<PingView>

/**
 * A codec callback that runs on the network loop: in the pass that read the frame, with the stream's send side to reply on, so
 * the reply leaves in that pass; only for a codec that yields views; and what it allocates is counted and reported.
 */
class LoopCallbackTests {
    private val loops = LoopSet(1, stack = testNetStack)

    @Volatile private var finished = false

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aViewCodecsCallbackRunsOnTheLoopAndItsReplyLeavesInTheSamePassWithoutAllocating() =
        recordedBlocking {
            // Preallocated: a boxed Long or a list append in the callback would itself be an allocation on the loop.
            val receivedPass = LongArray(MEASURED)
            val lastSend = LongArray(MEASURED)
            val onLoop = BooleanArray(MEASURED)
            withCoreServer(onConnection = { core -> core.public().handleStreams { echoBytes(this as QuicStream) } }) { server ->
                val client = connectCore(server.port, loops = loops)
                val loopName = client.loop.name
                val counts = client.loop.counts
                val stream =
                    client.connection
                        .public()
                        .openStream()
                        .getOrElse { error("no stream") }
                val codec = PingViewCodec()
                var remaining = WARM_UP
                var index = -1
                finished = false
                assertSame(
                    StreamReceive.Receiving,
                    stream.receiveFrames(codec) { ping: PingView, reply: QuicSendStream ->
                        if (index >= 0 && index < MEASURED) {
                            onLoop[index] = Thread.currentThread().name == loopName
                            lastSend[index] = counts.lastSendPass
                            receivedPass[index] = counts.passes
                        }
                        // A statement after the branches, not a call in each: a discarded Outcome as the value of an if-branch is boxed
                        // (16 B a call, measured on the loop thread), which is the compiler's, not trySend's.
                        if (remaining > 0) {
                            remaining--
                        } else if (index < MEASURED - 1) {
                            index++
                        } else {
                            // A flag, not a Deferred completed here: completing one resumes a parked waiter, which allocates (48 B once, on Linux).
                            finished = true
                            return@receiveFrames
                        }
                        reply.trySend(ping, codec)
                    },
                )
                stream.send.trySend(PingView(), codec)
                // Warm-up outside the strict mode: classes load and C2 compiles the path (WARM_UP calls); the measured rounds then allocate nothing.
                while (remaining > 0) kotlinx.coroutines.delay(10)
                // Held to zero: receive, decode, callback and the reply's trySend. The 16 B a call that this saw was not trySend's:
                // ThreadMXBean on the loop thread measured trySend at 0 B (its gate, place and submit each 0 B) when called as a
                // statement, and 16 B when its discarded Outcome was the value of an if-branch (the test's own boxing, fixed in the
                // callback below); the 48 B at worst came before C2 compiled the path, hence WARM_UP.
                // Held to zero in the smallest of 8 measured windows, not in one: the loop thread that crosses a method's C2 threshold
                // asks for the compile and is charged the request's constant-string resolution once (128 B and 272 B in one call on CI,
                // about 1 run in 8, none under -Xbatch or C1). A real allocation per frame shows in every window.
                var allocating = 0
                var last: LoopAllocationError? = null
                for (window in 0 until WINDOWS) {
                    try {
                        failOnLoopAllocation(budgetBytes = 0) {
                            index = 0
                            if (window > 0) {
                                finished = false
                                stream.send.trySend(PingView(), codec)
                            }
                            withTimeout(120.seconds) { while (!finished) kotlinx.coroutines.delay(5) }
                        }
                        break
                    } catch (overrun: LoopAllocationError) {
                        allocating++
                        last = overrun
                    }
                }
                assertTrue(allocating < WINDOWS, "every one of $WINDOWS windows allocated on the loop: $last")
                client.connection.close(com.ditchoom.quic.QuicError.NoError)
            }
            assertTrue(onLoop.all { it }, "every callback ran on the client's loop thread")
            // The reply queued by the callback of frame k is the last send before the pass that reads frame k + 1.
            for (i in 1 until MEASURED) {
                assertEquals(receivedPass[i - 1], lastSend[i], "reply $i left in the pass that ran callback ${i - 1}")
            }
        }

    @Test
    fun receivingAndDecodingAViewFrameOnTheLoopAllocatesNothing() =
        recordedBlocking {
            withCoreServer(onConnection = { core -> core.public().handleStreams { echoBytes(this as QuicStream) } }) { server ->
                val client = connectCore(server.port, loops = loops)
                val stream =
                    client.connection
                        .public()
                        .openStream()
                        .getOrElse { error("no stream") }
                val codec = PingViewCodec()
                val seen =
                    java.util.concurrent.atomic
                        .AtomicInteger()
                var sum = 0L
                stream.receiveFrames(codec) { ping: PingView, _: QuicSendStream ->
                    sum += ping.n
                    seen.incrementAndGet()
                }
                val ping = PingView().also { it.n = 7 }

                suspend fun roundOf(count: Int) {
                    val target = seen.get() + count
                    repeat(count) { stream.send.trySend(ping, codec) }
                    withTimeout(60.seconds) { while (seen.get() < target) kotlinx.coroutines.delay(5) }
                }
                repeat(15) { roundOf(100) }
                // Held to zero in the smallest of 8 measured rounds, not in one window: the loop thread that crosses a method's C2
                // threshold asks for the compile and is charged its constant-string resolution once (128 B in one call, about
                // 1 run in 8, base and new alike; none under -Xbatch or C1). A real allocation per frame shows in every round.
                var allocating = 0
                var last: LoopAllocationError? = null
                repeat(8) {
                    try {
                        failOnLoopAllocation(budgetBytes = 0) { repeat(3) { roundOf(100) } }
                    } catch (overrun: LoopAllocationError) {
                        allocating++
                        last = overrun
                    }
                }
                assertTrue(allocating < 8, "every one of 8 rounds allocated on the loop: $last")
                assertTrue(sum > 0)
                client.connection.close(com.ditchoom.quic.QuicError.NoError)
            }
        }

    @Test
    fun aCodecThatIsNotAViewCodecIsHandedItsFramesOnTheHandlerLaneNotTheLoop() =
        recordedBlocking {
            val thread = CompletableDeferred<String>()
            var loopName = ""
            withCoreServer(onConnection = { core -> core.public().handleStreams { echoBytes(this as QuicStream) } }) { server ->
                val client = connectCore(server.port, loops = loops)
                val stream =
                    client.connection
                        .public()
                        .openStream()
                        .getOrElse { error("no stream") }
                loopName = client.loop.name
                val codec = PingCodec()
                stream.receiveFrames(codec) { _: PingView, _: QuicSendStream -> thread.complete(Thread.currentThread().name) }
                stream.send.trySend(PingView(), codec)
                val name = withTimeout(30.seconds) { thread.await() }
                assertTrue(name != loopName, "a non-view codec ran on $name, the loop is $loopName")
                client.connection.close(com.ditchoom.quic.QuicError.NoError)
            }
        }

    @Test
    fun aCallbackThatAllocatesIsCountedReportedAndFailedByTheStrictMode() =
        recordedBlocking {
            val done = CompletableDeferred<Unit>()
            val kept = ArrayList<ByteArray>()
            var calls = 0
            withCoreServer(onConnection = { core -> core.public().handleStreams { echoBytes(this as QuicStream) } }) { server ->
                val client = connectCore(server.port, loops = loops)
                val stream =
                    client.connection
                        .public()
                        .openStream()
                        .getOrElse { error("no stream") }
                val codec = PingViewCodec()
                stream.receiveFrames(codec) { ping: PingView, reply: QuicSendStream ->
                    kept.add(ByteArray(4096))
                    if (++calls < 4) reply.trySend(ping, codec) else done.complete(Unit)
                }
                val before = LoopCallbackWatch.set(budgetBytes = 1024, sampleEvery = 1)
                val kept0 = FlightEvidence.keep()
                try {
                    stream.send.trySend(PingView(), codec)
                    withTimeout(30.seconds) { done.await() }
                    kotlinx.coroutines.delay(100)
                    val counts = client.connection.counts
                    assertTrue(counts.callbackAllocationOverruns >= 1, "overruns ${counts.callbackAllocationOverruns}")
                    assertTrue(counts.callbackAllocatedBytes >= 4096, "bytes ${counts.callbackAllocatedBytes}")
                    val facts = FlightEvidence.kept().filterIsInstance<CallbackAllocated>()
                    assertTrue(facts.any { it.bytes >= 4096 && it.budget == 1024L }, "$facts")
                } finally {
                    LoopCallbackWatch.restore(before)
                    if (kept0 is com.ditchoom.trace.KeepStart.Started) FlightEvidence.release()
                }
                // The strict mode of the testkit: the same kind of callback, default budget 0.
                calls = 0
                val again = CompletableDeferred<Unit>()
                val strictStream =
                    client.connection
                        .public()
                        .openStream()
                        .getOrElse { error("no stream") }
                strictStream.receiveFrames(codec) { ping: PingView, reply: QuicSendStream ->
                    kept.add(ByteArray(4096))
                    if (++calls < 2) reply.trySend(ping, codec) else again.complete(Unit)
                }
                val failed =
                    assertFailsWith<LoopAllocationError> {
                        failOnLoopAllocation {
                            strictStream.send.trySend(PingView(), codec)
                            withTimeout(30.seconds) { again.await() }
                        }
                    }
                assertTrue(failed.allocated.isNotEmpty(), "$failed")
                client.connection.close(com.ditchoom.quic.QuicError.NoError)
            }
        }

    private suspend fun echoBytes(stream: QuicStream) {
        stream.receive.seam.readEach { stream.send.seam.write(it) }
    }

    private companion object {
        const val WARM_UP = 20_000
        const val MEASURED = 100
        const val WINDOWS = 8
    }
}
