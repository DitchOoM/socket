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
import com.ditchoom.io.queue
import com.ditchoom.io.read
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.sched.SendRule
import com.ditchoom.quic.quiche.core.sched.sendRuleOfThisRuntime
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.allocationSamples
import com.ditchoom.quic.quiche.core.testing.loopGateOfThisStack
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.testing.withDescriptorsAbove127
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import java.time.Instant
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertTrue

private val realClock = RealClock(RealTime.Cost)

/** A message of one 8-byte field: the least a value can force on a codec. */
private class Tick(
    val n: Long,
)

/** A 4-byte count of the bytes after it, then the field. */
private object TickCodec : Codec<Tick>, FrameDetector {
    override val wireSize: WireSize = WireSize.atLeast(ByteCount.ZERO)

    private const val HEADER = 4

    override fun encode(
        buffer: WriteBuffer,
        value: Tick,
        context: EncodeContext,
    ) {
        buffer.writeInt(Long.SIZE_BYTES)
        buffer.writeLong(value.n)
    }

    override fun wireSize(
        value: Tick,
        context: EncodeContext,
    ): WireSize = WireSize.exact((HEADER + Long.SIZE_BYTES).bytes)

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): Tick {
        buffer.readInt()
        return Tick(buffer.readLong())
    }

    override fun frameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): FrameSize =
        if (stream.available() <
            baseOffset + HEADER
        ) {
            FrameSize.NeedsMoreData
        } else {
            FrameSize.declared(0, (HEADER + stream.peekInt(baseOffset)).toLong())
        }
}

/**
 * What an echo of values allocates per message on the client, on the loop's thread and the caller's, with the JVM's
 * per-thread counter after warm-up, as [CoreQuicAllocationTests] measures a byte-stream echo. Each side sends with
 * `send(value, encoder)` and receives with `receive(codec, maxFrameBytes)`. The caller's total is split into what the
 * codec and its value force (encoding, frame detection and decoding the same message with no transport, measured the
 * same way) and what is left, which is the transport's: the suspend calls, the frame's place in the stream's buffer, and
 * the continuation of a call that has to wait. A receive of a frame already held allocates no continuation, nor, where
 * callers send in place ([SendRule.InPlace]), does a send that quiche takes at once; under [SendRule.ByLoop] every send
 * waits for the loop.
 */
class FrameReceiveAllocationTests {
    @Test
    fun aPingPongEchoAllocatesTheCodecsAndTheWaitsContinuations() =
        measure("ping-pong", batch = 1, callerGate = PING_PONG_GATE, sends = sendRuleOfThisRuntime)

    @Test
    fun anEchoOfFramesAlreadyBufferedAllocatesLittleBeyondTheCodecWhereCallersSendInPlace() =
        measure("pipelined in place", batch = BATCH, callerGate = pipelinedGateOf(SendRule.InPlace), sends = SendRule.InPlace)

    @Test
    fun anEchoOfFramesAlreadyBufferedAllocatesLittleBeyondTheCodecWhereTheLoopSendsEverything() =
        measure("pipelined by loop", batch = BATCH, callerGate = pipelinedGateOf(SendRule.ByLoop), sends = SendRule.ByLoop)

    private fun pipelinedGateOf(rule: SendRule): Int =
        when (rule) {
            is SendRule.InPlace -> PIPELINED_GATE
            is SendRule.ByLoop -> PIPELINED_BY_LOOP_GATE
        }

    private fun measure(
        name: String,
        batch: Int,
        callerGate: Int,
        sends: SendRule,
    ) = recordedBlocking {
        withDescriptorsAbove127 {
            skipOnMissingNativeLib(FrameReceiveAllocationTests::class) {
                withCoreServer(realClock, sends = sends, onConnection = { connection ->
                    connection.public().acceptEachStream {
                        val (send, receive) = this as QuicStream
                        while (true) {
                            val tick = receive.read(TickCodec, BOUND.bytes) { tick: Tick -> tick }.getOrElse { break }
                            send.queue(tick, TickCodec)
                        }
                        send.closeWrite()
                    }
                }) { server ->
                    val loops = LoopSet(1, clock = realClock, sends = sends, stack = testNetStack)
                    val client = connectCore(realClock, server.port, loops = loops, factory = BufferPool.io)
                    val dispatcher = EchoCallerDispatcher(CALLER_THREAD)
                    val done = CompletableFuture<kotlin.Result<Report>>()
                    suspend { run(client, batch) }.startCoroutine(Continuation(dispatcher + Job()) { done.complete(it) })
                    val report = done.get(120, TimeUnit.SECONDS).getOrThrow()
                    println(
                        "[frame receive allocation: $name] loop %.1f B/echo, caller total %.1f B/echo (middle window %.1f, average %.1f), codec and value %.1f B/echo, transport %.1f B/echo\n%s\n%s"
                            .format(
                                report.loop,
                                report.caller,
                                report.callerMiddle,
                                report.callerAverage,
                                report.codec,
                                report.caller - report.codec,
                                report.windows,
                                report.where,
                            ),
                    )
                    client.connection.close(QuicError.NoError)
                    dispatcher.close()
                    loops.close()
                    val loopGate = loopGateOfThisStack(LOOP_GATE, JDK_LOOP_GATE)
                    assertTrue(
                        report.loop <= loopGate &&
                            report.caller <= callerGate &&
                            report.callerMiddle <= callerGate &&
                            report.callerAverage <= callerGate,
                        "$name: loop %.1f B (gate %d), caller total %.1f B, %.1f in its middle window, %.1f on average (gate %d; the codec and its value alone measure %.1f, %.1f of it the transport), %s, sampled from:\n%s"
                            .format(
                                report.loop,
                                loopGate,
                                report.caller,
                                report.callerMiddle,
                                report.callerAverage,
                                callerGate,
                                report.codec,
                                report.caller - report.codec,
                                report.windows,
                                report.where,
                            ),
                    )
                }
            }
        }
    }

    /** [batch] messages are sent before their echoes are read: 1 is ping-pong, more finds frames already buffered. */
    private suspend fun run(
        client: CoreClient,
        batch: Int,
    ): Report {
        val (send, receive) =
            client.connection
                .public()
                .open()
                .getOrElse { error("no stream was opened: $it") }
        for (round in 0 until WARM_UP / batch) echo(send, receive, batch)
        val codecBytes = codecOnly()
        val loopId = threadId(client.loop.name)
        val callerId = Thread.currentThread().id
        val recording = jdk.jfr.Recording()
        recording.enable("jdk.ObjectAllocationSample").with("throttle", "off").withStackTrace()
        recording.start()
        val from = Instant.now()
        val rounds =
            AllocationWindows.roundsOn(longArrayOf(loopId, callerId)) {
                for (round in 0 until PER_WINDOW / batch) echo(send, receive, batch)
            }
        val callerBytes = rounds.smallest(1).toDouble() / PER_WINDOW
        val loopBytes = rounds.smallest(0).toDouble() / PER_WINDOW
        val callerMiddle = rounds.median(1).toDouble() / PER_WINDOW
        val callerAverage = rounds.total(1).toDouble() / MEASURED
        val windows = "B/echo in each window: loop ${rounds.all(
            0,
        ).map { it / PER_WINDOW }}, caller ${rounds.all(1).map { it / PER_WINDOW }}"
        recording.stop()
        send.closeWrite()
        return Report(loopBytes, callerBytes, callerMiddle, callerAverage, codecBytes, windows, where(recording, from))
    }

    private suspend fun echo(
        send: QuicSendStream,
        receive: QuicReceiveStream,
        batch: Int,
    ) {
        for (i in 0 until batch) send.queue(Tick(i.toLong()), TickCodec).orReturn { error("not sent: $it") }
        for (i in 0 until batch) {
            check(
                receive.read(TickCodec, BOUND.bytes) { tick: Tick -> tick }.getOrElse { error("no echo: $it") }.n == i.toLong(),
            )
        }
    }

    /** What encoding, sizing and decoding one message allocates when nothing carries it anywhere. */
    private fun codecOnly(): Double {
        val carrier = BufferPool.io.allocate(HEADER_PLUS_FIELD.bytes)

        fun once(n: Long) {
            carrier.resetForWrite()
            TickCodec.encode(carrier, Tick(n), EncodeContext.Empty)
            carrier.resetForRead()
            TickCodec.frameSize(HeldBytes(carrier))
            TickCodec.decode(carrier, DecodeContext.Empty)
        }
        for (n in 0 until WARM_UP) once(n.toLong())
        val id = Thread.currentThread().id
        val bytes =
            AllocationWindows.smallestOn(id) { for (n in 0 until PER_WINDOW) once(n.toLong()) }.toDouble() / PER_WINDOW
        carrier.freeNativeMemory()
        return bytes
    }

    private class Report(
        val loop: Double,
        val caller: Double,
        val callerMiddle: Double,
        val callerAverage: Double,
        val codec: Double,
        val windows: String,
        val where: String,
    )

    private fun threadId(name: String): Long =
        Thread
            .getAllStackTraces()
            .keys
            .first { it.name == name }
            .id

    private fun where(
        recording: jdk.jfr.Recording,
        from: Instant,
    ): String {
        val dump =
            java.nio.file.Files
                .createTempFile("frame-receive", ".jfr")
        recording.dump(dump)
        val sites = HashMap<String, Long>()
        allocationSamples(dump) { it.startsWith(LOOP_THREAD) || it == CALLER_THREAD }
            .filter { it.startTime >= from }
            .forEach { e ->
                val frames =
                    e.stackTrace
                        ?.frames
                        .orEmpty()
                        .take(6)
                        .joinToString(" < ") { "${it.method.type.name.substringAfterLast('.')}.${it.method.name}" }
                sites.merge("[${e.thread?.javaName}] ${e.getClass("objectClass").name} @ $frames", e.getLong("weight"), Long::plus)
            }
        java.nio.file.Files
            .delete(dump)
        return sites.entries
            .sortedByDescending { it.value }
            .take(20)
            .joinToString("\n") { "  ${it.value / MEASURED} B/echo ${it.key}" }
    }

    private companion object {
        const val CALLER_THREAD = "frame-receive-alloc-caller"
        const val HEADER_PLUS_FIELD = 12
        const val BOUND = 4_096
        const val WARM_UP = 5_000

        /** Echoes in one window; a multiple of [BATCH]. */
        const val PER_WINDOW = 1_024
        const val MEASURED = PER_WINDOW * AllocationWindows.WINDOWS

        /** The outbox's pool node, pushed back as a sent value's chunk is freed: 18–25 B/echo measured on a Mac. */
        const val LOOP_GATE = 32

        /** The JDK stack's boxed descriptor per selector wake: 19.2 B/echo measured on Windows (run 44471687771). */
        const val JDK_LOOP_GATE = 48

        /**
         * Measured on a Mac: 760 B/echo ping-pong, 630 pipelined in place, 644 pipelined by the loop. The send's own
         * continuation is 283 of them; a receive's are its call, the stream's read and the wait it parks in.
         */
        const val PING_PONG_GATE = 900
        const val PIPELINED_GATE = 760
        const val PIPELINED_BY_LOOP_GATE = 780
        const val BATCH = 32
    }
}

/** Runs a caller's tasks on one thread of its own, from a bounded array queue so a hand-off allocates no node. */
private class EchoCallerDispatcher(
    name: String,
) : CoroutineDispatcher() {
    private val queue = ArrayBlockingQueue<Runnable>(QUEUE)
    private val thread =
        Thread({
            try {
                while (true) queue.take().run()
            } catch (_: InterruptedException) {
                // closed
            }
        }, name).apply { isDaemon = true }

    init {
        thread.start()
    }

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) = queue.put(block)

    fun close() = thread.interrupt()

    private companion object {
        const val QUEUE = 64
    }
}
