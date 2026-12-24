@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.io.testkit.contract

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.pool.foreignByteSegments
import com.ditchoom.io.ByteIn
import com.ditchoom.io.ByteOut
import com.ditchoom.io.Deadline
import com.ditchoom.io.SendStream
import com.ditchoom.io.read
import com.ditchoom.io.testkit.edge.OpaqueBuffer
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** How a message is handed to its one write. */
enum class MessageShape {
    /** In one buffer of the caller's. */
    OneBuffer,

    /** In one buffer whose memory the platform's own calls cannot take, so a stream copies it, and a long one in steps. */
    ForeignBuffer,

    /** In more buffers than an operating system takes in one call (1024). */
    ManyBuffers,

    /** Built in the stream's memory, which takes many pieces of it: still one write, and one message. */
    ManyPieces,
}

/** One write call of [size] bytes, all of them [letter], handed over as [shape] says. */
suspend fun ByteOut.writeMessage(
    letter: Char,
    size: ByteCount,
    shape: MessageShape,
    policy: Deadline = writePolicy,
): Outcome<Unit> {
    val eight = eightOf(letter)
    val eights = (size.inWholeBytes / Long.SIZE_BYTES).toInt()
    if (shape == MessageShape.ManyPieces) return write(policy) { repeat(eights) { writeLong(eight) } }
    val bytes = BufferFactory.Default.allocate(size)
    repeat(eights) { bytes.writeLong(eight) }
    bytes.resetForRead()
    return when (shape) {
        MessageShape.ForeignBuffer -> write(OpaqueBuffer(bytes), policy)
        MessageShape.ManyBuffers -> {
            val each = bytes.remaining() / MANY_BUFFERS
            val buffers = List(MANY_BUFFERS) { bytes.slice(it * each, each, bytes.byteOrder) }
            write(foreignByteSegments(buffers) { }, policy)
        }
        else -> write(bytes, policy)
    }
}

private fun eightOf(letter: Char): Long = letter.code.toLong() * 0x0101010101010101L

private const val MANY_BUFFERS = 2048

private val ASK_AGAIN = 50.milliseconds

/** More than a stream, a session or a connection holds by default. */
internal val LONG_MESSAGE: ByteCount = 4.MiB

/**
 * The rule of every byte writer's end ([SendStream.closeWrite]): a peer that reads a clean end has every message whole. [out] is the writer
 * under test, [into] what its peer reads; a message is [size] bytes, which must be more than the carrier holds, so its write waits for the
 * reader part way. An end that is not clean (a reset, a loss) says itself that something is missing, so it may follow a part.
 */
class WholeMessages(
    private val scope: CoroutineScope,
    private val out: SendStream,
    private val into: ByteIn,
    private val size: ByteCount,
    /**
     * The peer sends something back, whatever comes of it. A system may drop the reset of a connection it just sent bytes on (macOS does,
     * within 200 ms of them), and a peer that only reads then waits for ever; what it sends is answered with a reset again. Called again and
     * again until the peer heard the end.
     */
    private val peerSends: suspend () -> Unit = { },
) {
    private class Heard(
        /** Each message's letter with how many bytes of it came, in order; two runs of a letter are two entries. */
        val runs: List<Pair<Char, Long>>,
        val end: End,
    )

    /** The finish of one coroutine, asked for while another one's write still waits. */
    suspend fun theFinishWaitsForTheWriteBeforeIt(shape: MessageShape) {
        val hearing = Hearing()
        val writing = scope.async(start = CoroutineStart.UNDISPATCHED) { out.message('a', shape) }
        hearing.first()
        val closing = scope.async(start = CoroutineStart.UNDISPATCHED) { out.closeWrite() }
        val heard = hearing.rest()
        assertEquals(listOf('a' to size.inWholeBytes), heard.runs, "what came before ${heard.end}")
        if (heard.end !=
            End.PeerFinished
        ) {
            return assertTrue(closing.await().fold({ false }, { true }), "a finish that did not come is not told as one")
        }
        writing.await().mustSucceed()
        closing.await().mustSucceed()
    }

    suspend fun noFinishAfterAPart(shape: MessageShape) {
        val hearing = Hearing()
        val writing = scope.launch(start = CoroutineStart.UNDISPATCHED) { out.message('a', shape).fold({ }, { }) }
        hearing.first()
        writing.cancelAndJoin()
        hearing.restAfter { out.closeWrite() }.isWholeOrNotClean()
    }

    /** What the end of a scope does: the write and the finish that waits behind it are cancelled in one moment. */
    suspend fun noFinishAfterAPartWhenBothAreCancelled(shape: MessageShape) {
        val hearing = Hearing()
        val both =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                launch(start = CoroutineStart.UNDISPATCHED) { out.message('a', shape).fold({ }, { }) }
                launch(start = CoroutineStart.UNDISPATCHED) { out.closeWrite().fold({ }, { }) }
            }
        hearing.first()
        both.cancelAndJoin()
        hearing.restAfter { out.closeWrite() }.isWholeOrNotClean()
    }

    suspend fun noFinishAfterAPassedBound(shape: MessageShape) {
        val hearing = Hearing()
        // Nobody reads yet, so the write waits part way and its bound passes, however slow or fast the machine is.
        out.message('a', shape, Deadline.Within(20.milliseconds)).fold({ }, { })
        hearing.restAfter { out.closeWrite() }.isWholeOrNotClean()
    }

    suspend fun twoWritesStayWhole(shape: MessageShape) {
        val hearing = Hearing()
        val writes = listOf('a', 'b').map { scope.async(start = CoroutineStart.UNDISPATCHED) { out.message(it, shape) } }
        hearing.first()
        val closing = scope.async(start = CoroutineStart.UNDISPATCHED) { out.closeWrite() }
        val heard = hearing.rest()
        assertEquals(listOf('a' to size.inWholeBytes, 'b' to size.inWholeBytes), heard.runs, "what came before ${heard.end}")
        if (heard.end != End.PeerFinished) return
        writes.forEach { it.await().mustSucceed() }
        closing.await().mustSucceed()
    }

    /** What a peer reads after a part is never another message: it would take the two for one. */
    suspend fun noWriteAfterAPart(shape: MessageShape) {
        val hearing = Hearing()
        val writing = scope.launch(start = CoroutineStart.UNDISPATCHED) { out.message('a', shape).fold({ }, { }) }
        hearing.first()
        writing.cancelAndJoin()
        val heard =
            hearing.restAfter {
                out.message('b', shape).fold({ }, { })
                out.closeWrite()
            }
        if (heard.runs.size > 1) assertEquals('a' to size.inWholeBytes, heard.runs[0], "a message came after a part of the one before it")
        if (heard.end == End.PeerFinished) {
            assertEquals(listOf('a' to size.inWholeBytes, 'b' to size.inWholeBytes), heard.runs, "a clean end came after a part")
        }
    }

    /** The finish of one coroutine is cancelled while it waits for another one's write: that write, and a later finish, go on. */
    suspend fun aCancelledFinishLeavesTheWriteAlone(shape: MessageShape) {
        val hearing = Hearing()
        val writing = scope.async(start = CoroutineStart.UNDISPATCHED) { out.message('a', shape) }
        hearing.first()
        scope.launch(start = CoroutineStart.UNDISPATCHED) { out.closeWrite().fold({ }, { }) }.cancelAndJoin()
        val closing =
            scope.async(start = CoroutineStart.UNDISPATCHED) {
                writing.await().mustSucceed()
                out.closeWrite()
            }
        val heard = hearing.rest()
        assertEquals(listOf('a' to size.inWholeBytes), heard.runs, "what came before ${heard.end}")
        assertEquals(End.PeerFinished, heard.end)
        closing.await().mustSucceed()
    }

    private fun Heard.isWholeOrNotClean() {
        if (end == End.PeerFinished) assertEquals(listOf('a' to size.inWholeBytes), runs, "a clean end came after a part of the message")
    }

    private suspend fun SendStream.message(
        letter: Char,
        shape: MessageShape,
        policy: Deadline = Deadline.UntilClosed,
    ): Outcome<Unit> = writeMessage(letter, size, shape, policy)

    private inner class Hearing {
        private val runs = ArrayList<Pair<Char, Long>>()
        private var letter = ' '
        private var count = 0L

        /** The first bytes: a part is out, and the rest waits for this reader. */
        suspend fun first() = next().fold({ }, { throw AssertionError("no first bytes: $it") })

        suspend fun rest(): Heard {
            while (true) {
                next().fold({ }, {
                    endRun()
                    return when (it) {
                        is End -> Heard(runs, it)
                        else -> throw AssertionError("a read failed with $it")
                    }
                })
            }
        }

        /** [rest], as the writer's [finish] runs; one that failed cut the stream, which the peer may have to ask about ([peerSends]). */
        suspend fun restAfter(finish: suspend () -> Outcome<Unit>): Heard {
            val finishing = scope.async(start = CoroutineStart.UNDISPATCHED) { finish().fold({ true }, { false }) }
            val asking =
                scope.launch {
                    while (!finishing.await()) {
                        peerSends()
                        delay(ASK_AGAIN)
                    }
                }
            val heard = rest()
            asking.cancel()
            finishing.join()
            return heard
        }

        private suspend fun next(): Outcome<Unit> =
            into.read {
                while (remaining >= Long.SIZE_BYTES) {
                    // Eight of the run at a time: a message is tens of megabytes, and a native test build is not optimised.
                    val eight = readLong()
                    if (eight == eightOf(letter)) {
                        count += Long.SIZE_BYTES
                    } else {
                        for (shift in Long.SIZE_BITS - Byte.SIZE_BITS downTo 0 step Byte.SIZE_BITS) heard((eight ushr shift).toByte())
                    }
                }
                while (remaining > 0) heard(readByte())
            }

        private fun heard(byte: Byte) {
            val now = byte.toInt().toChar()
            if (now != letter) {
                endRun()
                letter = now
            }
            count++
        }

        private fun endRun() {
            if (count > 0L) runs += letter to count
            count = 0L
        }
    }
}
