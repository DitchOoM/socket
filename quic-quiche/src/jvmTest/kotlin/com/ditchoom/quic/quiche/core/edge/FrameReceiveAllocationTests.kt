package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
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
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.io.receive
import com.ditchoom.io.send
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.network
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.sched.SendRule
import com.ditchoom.quic.quiche.core.sched.sendRuleOfThisRuntime
import com.ditchoom.quic.quiche.core.testing.allocationSamples
import com.ditchoom.quic.quiche.core.testing.loopGateOfThisStack
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.testing.withDescriptorsAbove127
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import java.lang.management.ManagementFactory
import java.time.Instant
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertTrue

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
                withCoreServer(sends = sends, onConnection = { connection ->
                    connection.public().handleStreams {
                        val (send, receive) = this as QuicStream
                        while (true) {
                            val tick = receive.receive(TickCodec, BOUND.bytes) { tick: Tick -> tick }.getOrElse { break }
                            send.send(tick, TickCodec)
                        }
                        send.finish()
                    }
                }) { server ->
                    val loops = LoopSet(1, sends = sends, stack = testNetStack)
                    val client = connectCore(server.port, loops = loops, factory = BufferFactory.network())
                    val dispatcher = EchoCallerDispatcher(CALLER_THREAD)
                    val done = CompletableFuture<kotlin.Result<Report>>()
                    suspend { run(client, batch) }.startCoroutine(Continuation(dispatcher + Job()) { done.complete(it) })
                    val report = done.get(120, TimeUnit.SECONDS).getOrThrow()
                    println(
                        "[frame receive allocation: $name] loop %.1f B/echo, caller total %.1f B/echo, codec and value %.1f B/echo, transport %.1f B/echo\n%s"
                            .format(report.loop, report.caller, report.codec, report.caller - report.codec, report.where),
                    )
                    client.connection.close(QuicError.NoError)
                    dispatcher.close()
                    loops.close()
                    val loopGate = loopGateOfThisStack(LOOP_GATE, JDK_LOOP_GATE)
                    assertTrue(
                        report.loop <= loopGate && report.caller <= callerGate,
                        "$name: loop %.1f B (gate %d), caller total %.1f B (gate %d; the codec and its value alone measure %.1f, %.1f of it the transport), sampled from:\n%s"
                            .format(
                                report.loop,
                                loopGate,
                                report.caller,
                                callerGate,
                                report.codec,
                                report.caller - report.codec,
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
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val (send, receive) =
            client.connection
                .public()
                .openStream()
                .getOrElse { error("no stream was opened: $it") }
        for (round in 0 until WARM_UP / batch) echo(send, receive, batch)
        val codecBytes = codecOnly(threads)
        val loopId = threadId(client.loop.name)
        val callerId = Thread.currentThread().id
        val recording = jdk.jfr.Recording()
        recording.enable("jdk.ObjectAllocationSample").with("throttle", "off").withStackTrace()
        recording.start()
        val loopBefore = threads.getThreadAllocatedBytes(loopId)
        val callerBefore = threads.getThreadAllocatedBytes(callerId)
        val from = Instant.now()
        for (round in 0 until MEASURED / batch) echo(send, receive, batch)
        val callerBytes = (threads.getThreadAllocatedBytes(callerId) - callerBefore).toDouble() / MEASURED
        val loopBytes = (threads.getThreadAllocatedBytes(loopId) - loopBefore).toDouble() / MEASURED
        recording.stop()
        send.finish()
        return Report(loopBytes, callerBytes, codecBytes, where(recording, from))
    }

    private suspend fun echo(
        send: QuicSendStream,
        receive: QuicReceiveStream,
        batch: Int,
    ) {
        for (i in 0 until batch) send.send(Tick(i.toLong()), TickCodec).orReturn { error("not sent: $it") }
        for (i in 0 until batch) {
            check(
                receive.receive(TickCodec, BOUND.bytes) { tick: Tick -> tick }.getOrElse { error("no echo: $it") }.n == i.toLong(),
            )
        }
    }

    /** What encoding, sizing and decoding one message allocates when nothing carries it anywhere. */
    private fun codecOnly(threads: com.sun.management.ThreadMXBean): Double {
        val carrier = BufferFactory.network().allocate(HEADER_PLUS_FIELD.bytes)

        fun once(n: Long) {
            carrier.resetForWrite()
            TickCodec.encode(carrier, Tick(n), EncodeContext.Empty)
            carrier.resetForRead()
            TickCodec.frameSize(HeldBytes(carrier))
            TickCodec.decode(carrier, DecodeContext.Empty)
        }
        for (n in 0 until WARM_UP) once(n.toLong())
        val id = Thread.currentThread().id
        val before = threads.getThreadAllocatedBytes(id)
        for (n in 0 until MEASURED) once(n.toLong())
        val bytes = (threads.getThreadAllocatedBytes(id) - before).toDouble() / MEASURED
        carrier.freeNativeMemory()
        return bytes
    }

    private class Report(
        val loop: Double,
        val caller: Double,
        val codec: Double,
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
        const val MEASURED = 20_000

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
