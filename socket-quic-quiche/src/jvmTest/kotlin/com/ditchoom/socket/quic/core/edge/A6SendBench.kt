@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.managed
import com.ditchoom.socket.quic.FlowControl
import com.ditchoom.socket.quic.IdleTimeout
import com.ditchoom.socket.quic.LentSend
import com.ditchoom.socket.quic.QuicSendStream
import com.ditchoom.socket.quic.StreamSend
import com.ditchoom.socket.quic.core.loop.LoopSet
import com.ditchoom.socket.quic.core.testing.testNetStack
import com.ditchoom.socket.quic.getOrElse
import com.ditchoom.socket.quic.readEach
import com.ditchoom.socket.testkit.flight.recordedBlocking
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import java.io.File
import java.lang.management.ManagementFactory
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * A6 and the value-placement comparison, over a real loopback QUIC connection on the JVM. Skipped unless the
 * environment names it: `A6_BENCH=placement` (ROLLBACK against CONTINUE), `A6_BENCH=lent` (lent send against in-place
 * encode), or `A6_BENCH=all`. `A6_ROUNDS` sets the measured rounds per arm (default 9), `A6_WARMUP` the discarded ones
 * (default 2), `A6_SCALE` the sends per round (default 1.0), `A6_LENT_PLACING` the scheme the lent comparison runs on
 * (default Rollback).
 *
 * Rounds are interleaved A, B, A, B, each on a stream of its own opened after [valuePlacing] is set, so each stream's
 * queue takes the arm's scheme. A round times the caller's send loop (ns per send), counts what the caller's thread and
 * the client's loop thread allocated over it (B per send), and times until the server read the stream's FIN (MiB/s). The
 * server counts every byte; in each arm's first warm-up round it also checks a positional hash of the whole stream, so a
 * scheme that misplaces a byte fails instead of looking fast.
 */
class A6SendBench {
    private val loops = LoopSet(1, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun placement() {
        if (!wanted("placement")) return
        bench("placement", placementCases())
    }

    @Test
    fun lent() {
        if (!wanted("lent")) return
        bench("lent", lentCases())
    }

    private fun wanted(which: String): Boolean = System.getenv("A6_BENCH").let { it == which || it == "all" }

    // ---- cases ----

    private fun placementCases(): List<Case> {
        val rollback = ValuePlacing.Rollback
        val goOn = ValuePlacing.Continue

        fun twoArms(
            values: List<Any>,
            encoder: Encoder<Any>,
        ): List<Arm> =
            listOf(
                Arm("ROLLBACK", rollback, ValuesSender(values, encoder)),
                Arm("CONTINUE", goOn, ValuesSender(values, encoder)),
            )
        val small = (16..64 step 8).map { payload(it - 1) }
        val near = listOf(5 * KIB, 7 * KIB, 9 * KIB).map { payload(it) }
        val text = listOf(6 * KIB, 7 * KIB, 8 * KIB).map { textOf(it) }
        val four = listOf(payload(4 * KIB))
        val bulk = listOf(payload(64 * KIB))
        return listOf(
            Case("small 16-64 B, BackPatch", sends(1_500_000), twoArms(small, BytesFrame(stated = false))),
            Case("near room 5/7/9 KiB, BackPatch", sends(20_000), twoArms(near, BytesFrame(stated = false))),
            Case("near room 5/7/9 KiB, Exact", sends(20_000), twoArms(near, BytesFrame(stated = true))),
            Case("near room UTF-8 6/7/8 KiB, patched", sends(20_000), twoArms(text, TextFrame)),
            Case("4 KiB, BackPatch", sends(40_000), twoArms(four, BytesFrame(stated = false))),
            Case("64 KiB bulk, BackPatch", sends(3_000), twoArms(bulk, BytesFrame(stated = false))),
        )
    }

    private fun lentCases(): List<Case> {
        val placing = ValuePlacing.valueOf(System.getenv("A6_LENT_PLACING") ?: "Rollback")

        fun arms(size: Int): List<Arm> {
            val bytes = payload(size)
            return listOf(
                Arm("lent", placing, LentSender(bytes)),
                Arm("in-place", placing, ValuesSender(listOf(bytes), RawBytes)),
            )
        }
        return listOf(
            Case("1 KiB bulk", sends(150_000), arms(KIB)),
            Case("64 KiB bulk", sends(3_000), arms(64 * KIB)),
        )
    }

    private fun sends(base: Int): Int = (base * (System.getenv("A6_SCALE")?.toDoubleOrNull() ?: 1.0)).toInt().coerceAtLeast(1)

    // ---- the run ----

    private fun bench(
        name: String,
        cases: List<Case>,
    ) = recordedBlocking {
        val warmUp = System.getenv("A6_WARMUP")?.toIntOrNull() ?: 2
        val measured = System.getenv("A6_ROUNDS")?.toIntOrNull() ?: 9
        val got = Channel<Received>(Channel.UNLIMITED)
        val check = AtomicReference(Check.CountOnly)
        withCoreServer(options = options, onConnection = { core ->
            core.public().handleStreams { incoming ->
                val checking = check.load()
                var bytes = 0L
                var hash = 0L
                ValueSendTests.receiveOf(incoming).readEach { buffer ->
                    bytes += buffer.remaining()
                    when (checking) {
                        Check.Hash -> while (buffer.hasRemaining()) hash = hash * HASH + (buffer.readByte().toInt() and BYTE)
                        Check.CountOnly -> buffer.position(buffer.limit())
                    }
                }
                got.send(Received(bytes, hash))
            }
        }) { server ->
            val client = connectCore(server.port, loops = loops, options = options).connection.public()
            val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
            val self = Thread.currentThread().id
            val loopThreads =
                Thread.getAllStackTraces().keys.filter {
                    it.name.startsWith(LoopSet.THREAD_PREFIX) && !it.name.startsWith(LoopSet.HANDLER_THREAD_PREFIX)
                }
            val loopIds = loopThreads.map { it.id }.toLongArray()

            fun loopAllocated(): Long = loopIds.sumOf { threads.getThreadAllocatedBytes(it) }
            val report = StringBuilder()

            fun say(line: String) {
                println(line)
                report.appendLine(line)
            }
            say(
                "[a6] $name: client loop threads ${loopThreads.map {
                    it.name
                }}; warm-up $warmUp, measured $measured rounds per arm, interleaved",
            )
            for (case in cases) {
                val expected = expectedOf(case)
                val samples = case.arms.associateWith { ArrayList<Sample>() }
                for (round in 0 until warmUp + measured) {
                    for (arm in case.arms) {
                        val checking = if (round == 0) Check.Hash else Check.CountOnly
                        valuePlacing.store(arm.placing)
                        check.store(checking)
                        val (send, _) = client.openStream().getOrElse { fail("no stream was opened: $it") }
                        val loopBefore = loopAllocated()
                        val callerBefore = threads.getThreadAllocatedBytes(self)
                        val start = System.nanoTime()
                        arm.sender.sendAll(send, case.sends)
                        val sent = System.nanoTime()
                        val callerAfter = threads.getThreadAllocatedBytes(self)
                        send.finish()
                        val received = withTimeout(RECEIVE_WAIT) { got.receive() }
                        val done = System.nanoTime()
                        val loopAfter = loopAllocated()
                        if (received.bytes !=
                            expected.bytes
                        ) {
                            fail("${case.name} ${arm.name}: received ${received.bytes} B, sent ${expected.bytes} B")
                        }
                        if (checking == Check.Hash &&
                            received.hash != expected.hash
                        ) {
                            fail("${case.name} ${arm.name}: the stream's bytes differ from the values sent")
                        }
                        if (round >= warmUp) {
                            samples.getValue(arm) +=
                                Sample(
                                    nsPerSend = (sent - start).toDouble() / case.sends,
                                    callerBytes = (callerAfter - callerBefore).toDouble() / case.sends,
                                    loopBytes = (loopAfter - loopBefore).toDouble() / case.sends,
                                    mibPerSecond = expected.bytes / MIB / ((done - start) / 1e9),
                                )
                        }
                    }
                }
                say("[a6] ${case.name}: ${case.sends} sends/round, ${expected.bytes / case.sends} B/send on the wire")
                for (arm in case.arms) {
                    val s = samples.getValue(arm)
                    say(
                        "[a6]   %-9s ns/send %s | caller B/send %s | loop B/send %s | MiB/s %s".format(
                            arm.name,
                            spread(s.map { it.nsPerSend }),
                            spread(s.map { it.callerBytes }),
                            spread(s.map { it.loopBytes }),
                            spread(s.map { it.mibPerSecond }),
                        ),
                    )
                }
                val (a, b) = case.arms
                val ma = median(samples.getValue(a).map { it.nsPerSend })
                val mb = median(samples.getValue(b).map { it.nsPerSend })
                val ta = median(samples.getValue(a).map { it.mibPerSecond })
                val tb = median(samples.getValue(b).map { it.mibPerSecond })
                say(
                    "[a6]   ${b.name} vs ${a.name}: ns/send %+.1f %%, MiB/s %+.1f %%".format((mb - ma) / ma * 100, (tb - ta) / ta * 100),
                )
            }
            valuePlacing.store(ValuePlacing.Rollback)
            File("build/a6-bench").mkdirs()
            File("build/a6-bench/$name.txt").writeText(report.toString())
            client.close()
        }
    }

    /** The bytes and positional hash a round of [case] puts on the wire, from its values encoded once on the heap. */
    private fun expectedOf(case: Case): Expected {
        val wires =
            case.arms
                .first()
                .sender
                .wires()
        var bytes = 0L
        var hash = 0L
        for (i in 0 until case.sends) {
            val wire = wires[i % wires.size]
            bytes += wire.size
            for (b in wire) hash = hash * HASH + (b.toInt() and BYTE)
        }
        return Expected(bytes, hash)
    }

    // ---- senders ----

    private sealed interface Sender {
        suspend fun sendAll(
            send: QuicSendStream,
            count: Int,
        )

        /** Each distinct value's wire bytes, in the order sends cycle through them. */
        fun wires(): List<ByteArray>
    }

    /** `trySend(value, encoder)` of [values] in turn, waiting for room when the queue is full. */
    private class ValuesSender(
        private val values: List<Any>,
        private val encoder: Encoder<Any>,
    ) : Sender {
        private val all = values.toTypedArray()

        override suspend fun sendAll(
            send: QuicSendStream,
            count: Int,
        ) {
            var i = 0
            while (i < count) {
                when (val sent = send.trySend(all[i % all.size], encoder)) {
                    StreamSend.Sent -> i++
                    is StreamSend.NotSent.WindowFull -> sent.awaitRoom()
                    else -> fail("not sent: $sent")
                }
            }
        }

        override fun wires(): List<ByteArray> =
            values.map { value ->
                val heap = BufferFactory.managed().allocate(4 * MIB_INT)
                encoder.encode(heap, value, EncodeContext.Empty)
                heap.resetForRead()
                heap.readByteArray(heap.remaining())
            }
    }

    /** `lend(size)`, filled from [bytes], handed over with `trySend(lent)`, waiting for room when the queue is full. */
    private class LentSender(
        private val bytes: ByteArray,
    ) : Sender {
        override suspend fun sendAll(
            send: QuicSendStream,
            count: Int,
        ) {
            repeat(count) {
                val lent = send.lend(bytes.size)
                lent.bytes.resetForWrite()
                lent.bytes.writeBytes(bytes)
                lent.bytes.resetForRead()
                while (true) {
                    when (val sent = send.trySend(lent)) {
                        LentSend.Sent -> break
                        is LentSend.NotSent ->
                            when (val why = sent.why) {
                                is StreamSend.NotSent.WindowFull -> why.awaitRoom()
                                else -> fail("not sent: $why")
                            }
                    }
                }
            }
        }

        override fun wires(): List<ByteArray> = listOf(bytes)
    }

    // ---- encoders ----

    /** A QUIC varint length, then the payload's bytes: its size [stated] exactly, or found by encoding. */
    private class BytesFrame(
        private val stated: Boolean,
    ) : Encoder<Any> {
        override fun encode(
            buffer: WriteBuffer,
            value: Any,
            context: EncodeContext,
        ) {
            val bytes = value as ByteArray
            writeVarint(buffer, bytes.size)
            buffer.writeBytes(bytes)
        }

        override fun wireSize(
            value: Any,
            context: EncodeContext,
        ): WireSize = if (stated) WireSize.Exact(varintSize((value as ByteArray).size) + value.size) else WireSize.BackPatch
    }

    /** A four-byte length placeholder, the UTF-8 text, then the length patched in, as a generated codec does. */
    private object TextFrame : Encoder<Any> {
        override fun encode(
            buffer: WriteBuffer,
            value: Any,
            context: EncodeContext,
        ) {
            val start = buffer.position()
            buffer.writeInt(0)
            buffer.writeString(value as String, Charset.UTF8)
            val end = buffer.position()
            buffer.position(start)
            buffer.writeInt(end - start - Int.SIZE_BYTES)
            buffer.position(end)
        }

        override fun wireSize(
            value: Any,
            context: EncodeContext,
        ): WireSize = WireSize.BackPatch
    }

    /** The payload's bytes alone, their size stated: the same bytes a lent buffer carries. */
    private object RawBytes : Encoder<Any> {
        override fun encode(
            buffer: WriteBuffer,
            value: Any,
            context: EncodeContext,
        ) {
            buffer.writeBytes(value as ByteArray)
        }

        override fun wireSize(
            value: Any,
            context: EncodeContext,
        ): WireSize = WireSize.Exact((value as ByteArray).size)
    }

    // ---- parts ----

    private class Case(
        val name: String,
        val sends: Int,
        val arms: List<Arm>,
    )

    private class Arm(
        val name: String,
        val placing: ValuePlacing,
        val sender: Sender,
    )

    private class Sample(
        val nsPerSend: Double,
        val callerBytes: Double,
        val loopBytes: Double,
        val mibPerSecond: Double,
    )

    private class Received(
        val bytes: Long,
        val hash: Long,
    )

    private class Expected(
        val bytes: Long,
        val hash: Long,
    )

    private enum class Check { Hash, CountOnly }

    private companion object {
        const val KIB = 1024
        const val MIB = 1024.0 * 1024.0
        const val MIB_INT = 1024 * 1024
        const val HASH = 31L
        const val BYTE = 0xFF
        val RECEIVE_WAIT = 120.seconds

        val options =
            coreTestOptions.copy(
                idleTimeout = IdleTimeout.After(60.seconds),
                flowControl =
                    FlowControl(
                        initialMaxData = 64L * MIB_INT,
                        initialMaxStreamDataBidiLocal = 16L * MIB_INT,
                        initialMaxStreamDataBidiRemote = 16L * MIB_INT,
                    ),
            )

        /** [size] bytes, each its index's low byte. */
        fun payload(size: Int): ByteArray = ByteArray(size) { (it * 7 + 3).toByte() }

        /** UTF-8 text of about [bytes] bytes mixing one- to four-byte sequences, so one straddles any chunk boundary. */
        fun textOf(bytes: Int): String {
            val unit = "aé€𝄞" // 1 + 2 + 3 + 4 bytes
            return unit.repeat(bytes / 10)
        }

        fun varintSize(n: Int): Int =
            when {
                n < 64 -> 1
                n < 16_384 -> 2
                else -> 4
            }

        fun writeVarint(
            buffer: WriteBuffer,
            n: Int,
        ) {
            when (varintSize(n)) {
                1 -> buffer.writeByte(n.toByte())
                2 -> buffer.writeShort((0x4000 or n).toShort())
                else -> buffer.writeInt(0x80000000.toInt() or n)
            }
        }

        fun median(of: List<Double>): Double = of.sorted()[of.size / 2]

        fun spread(of: List<Double>): String {
            val sorted = of.sorted()
            return "%.1f [%.1f-%.1f]".format(sorted[sorted.size / 2], sorted.first(), sorted.last())
        }
    }
}
