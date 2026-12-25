@file:OptIn(InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.outcome.End
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.HeldBudget
import com.ditchoom.sansio.testkit.conformance.HeldBuffers
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.sansio.testkit.conformance.script
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.time.Duration

private const val FRAME_PREFIX = 2

private fun id(rule: String) = CaseId.Draft("socket-io", "chunked reads", rule)

/** A frame of a 2-byte length and that many bytes of [fill]. */
private fun frame(
    length: Int,
    fill: Int,
): ByteArray = byteArrayOf((length shr 8).toByte(), length.toByte()) + ByteArray(length) { fill.toByte() }

private fun bufferOf(bytes: ByteArray): ReadBuffer {
    val b = BufferFactory.managed().allocate(bytes.size.coerceAtLeast(1).bytes)
    for (byte in bytes) b.writeByte(byte)
    b.resetForRead()
    return b
}

/** Frames of a 2-byte length, which a link joins when they arrive in pieces. */
private object Framed : Decoder<Int>, FrameDetector {
    override fun frameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): FrameSize {
        if (stream.available() - baseOffset < FRAME_PREFIX) return FrameSize.NeedsMoreData
        val length = stream.peekShort(baseOffset).toInt() and 0xFFFF
        return FrameSize.declared(FRAME_PREFIX, length.toLong())
    }

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): Int {
        val length = buffer.readShort().toInt() and 0xFFFF
        var sum = length
        repeat(length) { sum += buffer.readByte().toInt() }
        return sum
    }
}

/** What a run of the link's reads saw: what it read, in order. */
private fun <T> runNow(block: suspend () -> T): T {
    var outcome: Result<T>? = null
    block.startCoroutine(Continuation(EmptyCoroutineContext) { outcome = it })
    return checkNotNull(outcome) { "the read waited: a script's source answers at once" }.getOrThrow()
}

private class ScriptedLink(
    pieces: List<ReadBuffer>,
) : ByteIn {
    private val queue = ArrayDeque(pieces)
    private val source =
        object : ChunkReads {
            override suspend fun next(deadline: Duration): Any = queue.removeFirstOrNull() ?: End.PeerFinished
        }

    override val readPolicy: Deadline = Deadline.UntilClosed
    override val scopedReads: ScopedReads =
        ChunkedReads(
            source,
            clock = MonotonicClock,
            memory = BufferPool(ThreadingMode.MultiThreaded, maxPoolSize = 0, factory = HeldBuffers()),
        )

    fun close() = scopedReads.close()
}

/**
 * What a link holds while a peer cuts its bytes: every row is read through the real [ChunkedReads], whose staging buffers
 * come from a [HeldBuffers], so a link that kept a buffer for each piece a peer sent would fail the byte-by-byte run.
 */
internal class ChunkedReadsCutTest : ConformanceTable<List<Int>>("io-chunked-reads-cuts") {
    // A row reads each byte a few times at most; a join is staged in one pool buffer, whole or cut finely.
    override val workBudget get() = WorkBudget(base = 64, perByte = 24)

    override val heldBudget get() = HeldBudget(base = 64L * 1024, perByte = 2)

    private val wide = frame(3000, 7)

    override val cases: List<Case<List<Int>>> =
        listOf(
            Case(id("a frame joined from pieces is decoded whole"), script { peer(bufferOf(wide)) }, listOf(3000 + 7 * 3000)),
            Case(
                id("frames back to back are each decoded"),
                script { peer(bufferOf(frame(10, 1) + frame(300, 2) + frame(1, 3))) },
                listOf(10 + 10, 300 + 600, 1 + 3),
            ),
            Case(
                id("a read that waits for more bytes than any piece holds gets them in one block"),
                script {
                    peer(bufferOf(ByteArray(5000) { 1 }))
                },
                listOf(5000),
            ),
        )

    override fun observe(
        case: Case<List<Int>>,
        steps: List<Step>,
    ): List<Int> {
        val link = ScriptedLink(steps.filterIsInstance<Step.Peer>().map { it.bytes })
        val seen = ArrayList<Int>()
        runNow {
            if (case.id == cases[2].id) {
                link.read(atLeast = 5000) { seen.add(remaining) }.fold({}, {})
            } else {
                while (link.read<Int, Framed, Boolean>(Framed) { seen.add(it) }.fold({ true }, { false })) Unit
            }
        }
        link.close()
        return seen
    }
}
