@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)
@file:MustUseReturnValues

package com.ditchoom.io.testkit.contract

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.foreignByteSegments
import com.ditchoom.buffer.use
import com.ditchoom.io.ByteIn
import com.ditchoom.io.ByteOut
import com.ditchoom.io.Deadline
import com.ditchoom.io.SendStream
import com.ditchoom.io.read
import com.ditchoom.io.testkit.edge.OpaqueBuffer
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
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

/**
 * One write call of [size] bytes, all of them [letter], handed over as [shape] says. However it ends, the memory is written over with [NOT_SENT]
 * before this returns: it is the caller's again.
 *
 * However it ends, the position and the limit of a buffer it was lent say so ([ByteOutContract]): both at the end once the write went, else the
 * position inside what was lent and the limit where it was.
 */
suspend fun ByteOut.writeMessage(
    letter: Char,
    size: ByteCount,
    shape: MessageShape,
    policy: Deadline = writePolicy,
): Outcome<Unit, Failure> = writeMessage(letter, size, shape, policy) { }

/** [writeMessage], telling how many bytes a buffer of the caller's says were taken of a write that did not go: [stoppedAt]. */
private suspend inline fun ByteOut.writeMessage(
    letter: Char,
    size: ByteCount,
    shape: MessageShape,
    policy: Deadline,
    stoppedAt: (Int) -> Unit,
): Outcome<Unit, Failure> {
    if (shape == MessageShape.ManyPieces) {
        return runOf(letter).use { run ->
            write(policy) {
                repeat((size.inWholeBytes / RUN.inWholeBytes).toInt()) {
                    run.position(0)
                    write(run)
                }
            }
        }
    }
    return BufferFactory.Default.allocate(size).use { bytes ->
        bytes.fill(letter.code.toByte())
        bytes.resetForRead()
        val length = bytes.limit()
        var went = false
        try {
            when (shape) {
                MessageShape.ForeignBuffer -> write(OpaqueBuffer(bytes), policy).also { went = it.isOk() }
                MessageShape.ManyBuffers -> {
                    val each = bytes.remaining() / MANY_BUFFERS
                    val buffers = List(MANY_BUFFERS) { bytes.slice(it * each, each, bytes.byteOrder) }
                    write(foreignByteSegments(buffers) { }, policy)
                }
                else -> write(bytes, policy).also { went = it.isOk() }
            }
        } finally {
            // The buffers of a group are the write's own, so they are not looked at again.
            if (shape != MessageShape.ManyBuffers) {
                assertEquals(length, bytes.limit(), "the limit of a buffer that was lent")
                assertTrue(
                    bytes.position() in (if (went) length else 0)..length,
                    "sent whole: $went, and the position is at ${bytes.position()} of $length",
                )
                if (!went) stoppedAt(bytes.position())
            }
            bytes.resetForWrite()
            bytes.fill(NOT_SENT.code.toByte())
        }
    }
}

private fun Outcome<Unit, Failure>.isOk(): Boolean = fold({ true }, { false })

/** [RUN] bytes of [letter]: messages are made and compared a run at a time, since a native test build is not optimised. */
private fun runOf(letter: Char): PlatformBuffer =
    BufferFactory.Default.allocate(RUN).also {
        it.fill(letter.code.toByte())
        it.resetForRead()
    }

private val RUN = 16.KiB

/** What a caller's memory holds once its write returned or threw. */
private const val NOT_SENT = '!'

private const val MANY_BUFFERS = 2048

/** More than the 200 ms in which macOS sends one reset of a connection and drops the next ones: a peer that asks more often is never answered. */
private val ASK_AGAIN = 250.milliseconds

/** More than a stream, a session or a connection holds by default. */
internal val LONG_MESSAGE: ByteCount = 4.MiB

/**
 * The rule of every byte writer's end ([SendStream.closeWrite]): a peer that reads a clean end has every message whole. [out] is the writer
 * under test, [into] what its peer reads; a message is [size] bytes, which must be more than the carrier holds, so its write waits for the
 * reader part way. An end that is not clean (a reset, a loss) says itself that something is missing, so it may follow a part.
 * Whatever the end, the peer reads nothing but the messages' own bytes.
 */
class WholeMessages(
    private val scope: CoroutineScope,
    private val out: SendStream,
    private val into: ByteIn,
    private val size: ByteCount,
    /** Closes [out]'s side of what carries it. */
    val leftClose: PairClose,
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
        // Nobody reads yet, so the write cannot end and its bound passes, however slow or fast the machine is.
        val failed = out.message('a', shape, Deadline.Within(20.milliseconds)).fold({ false }, { true })
        val heard = hearing.restAfter { out.closeWrite() }
        // A message goes whole or not at all: the bound may pass before its first byte goes, and a clean end after nothing is right then.
        if (failed && heard.runs.isEmpty()) {
            // Nothing went and the stream goes on: a caller that sends the rest of its buffer sends all of it.
            if (heard.end == End.PeerFinished) assertEquals(0, claimed, "the position after a write of which nothing went")
            return
        }
        heard.isWholeOrNotClean()
    }

    /**
     * The bound had passed at the call: the stream takes what it can take at once, or nothing. With nothing out the stream is as it was, so the
     * next message and the finish go on; after a part it ends, and says so.
     */
    suspend fun nothingFollowsAPartWhenTheBoundHadPassedAtTheCall(shape: MessageShape) {
        val hearing = Hearing()
        out.message('a', shape, Deadline.Within(Duration.ZERO)).fold({ }, { })
        val heard =
            hearing.restAfter {
                out.message('b', shape).fold({ }, { })
                out.closeWrite()
            }
        val whole = listOf('a', 'b').map { it to size.inWholeBytes }
        if (heard.runs.size > 1) assertEquals(whole[0], heard.runs[0], "a message came after a part of the one before it")
        if (heard.end == End.PeerFinished) {
            assertTrue(heard.runs == whole || heard.runs == whole.drop(1), "a clean end came after ${heard.runs}")
        }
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

    /** What carries the stream is closed while a write waits: the peer has all of the message, or an end that is not clean. */
    suspend fun noCleanEndAfterAPartWhenClosedUnderAWrite(
        shape: MessageShape,
        close: suspend () -> Unit,
    ) {
        val hearing = Hearing()
        val writing = scope.launch(start = CoroutineStart.UNDISPATCHED) { out.message('a', shape).fold({ }, { }) }
        hearing.first()
        hearing.restAfterClose(close).isWholeOrNotClean()
        // However the message went, its writer is told, and does not wait for a peer that is gone.
        writing.join()
    }

    /** What carries the stream is closed after a write was cancelled part way: as [noCleanEndAfterAPartWhenClosedUnderAWrite]. */
    suspend fun noCleanEndAfterAPartWhenClosedAfterACancel(
        shape: MessageShape,
        close: suspend () -> Unit,
    ) {
        val hearing = Hearing()
        val writing = scope.launch(start = CoroutineStart.UNDISPATCHED) { out.message('a', shape).fold({ }, { }) }
        hearing.first()
        writing.cancelAndJoin()
        hearing.restAfterClose(close).isWholeOrNotClean()
    }

    /** How many bytes the last write that did not go left in front of its position, as sent. */
    private var claimed = 0

    private fun Heard.isWholeOrNotClean() {
        if (end == End.PeerFinished) assertEquals(listOf('a' to size.inWholeBytes), runs, "a clean end came after a part of the message")
    }

    private suspend fun SendStream.message(
        letter: Char,
        shape: MessageShape,
        policy: Deadline = Deadline.UntilClosed,
    ): Outcome<Unit, Failure> = writeMessage(letter, size, shape, policy) { claimed = it }

    private inner class Hearing {
        private val runs = ArrayList<Pair<Char, Long>>()
        private var letter = ' '
        private var count = 0L

        /** What the bytes of the run that is heard are compared with. */
        private var expected = runOf(letter)

        /** The first bytes: a part is out, and the rest waits for this reader. */
        suspend fun first() = next().fold({ }, { throw AssertionError("no first bytes: $it") })

        suspend fun rest(): Heard {
            while (true) {
                next().fold({ }, {
                    endRun()
                    return when (it) {
                        is End -> {
                            expected.freeIfNeeded()
                            Heard(runs, it)
                        }
                        else -> throw AssertionError("a read failed with $it")
                    }
                })
            }
        }

        /** [rest], as the writer's [finish] runs; one that failed cut the stream, which the peer may have to ask about ([peerSends]). */
        suspend fun restAfter(finish: suspend () -> Outcome<Unit, Failure>): Heard = restAfterEnd { finish().fold({ true }, { false }) }

        /** [rest], as the writer's side is closed, which does not say how the end went. */
        suspend fun restAfterClose(close: suspend () -> Unit): Heard =
            restAfterEnd {
                close()
                false
            }

        /** [rest], as [end] runs and answers whether the peer hears a clean end for certain. */
        private suspend fun restAfterEnd(end: suspend () -> Boolean): Heard {
            val finishing = scope.async(start = CoroutineStart.UNDISPATCHED) { end() }
            val asking =
                scope.launch {
                    while (!finishing.await()) {
                        delay(ASK_AGAIN)
                        peerSends()
                    }
                }
            val heard = rest()
            asking.cancel()
            finishing.join()
            return heard
        }

        private suspend fun next(): Outcome<Unit, Failure> =
            into.read {
                val bytes = unguarded()
                // per-byte: a turn is a run of up to 16 KiB, and its first byte says which letter it is
                while (bytes.hasRemaining()) {
                    val now = bytes[bytes.position()].toInt().toChar()
                    if (now != letter) nextRunIs(now)
                    count += bytes.skipWhatIs(expected)
                }
            }

        /** Skips the leading bytes that are [expected]'s, as many as it has, and says how many: one or more, since the first one is. */
        private fun ReadBuffer.skipWhatIs(expected: ReadBuffer): Int {
            val from = position()
            val end = limit()
            setLimit(minOf(end, from + expected.remaining()))
            val differs = mismatch(expected)
            val same = if (differs < 0) remaining() else differs
            setLimit(end)
            position(from + same)
            return same
        }

        private fun nextRunIs(now: Char) {
            endRun()
            letter = now
            expected.freeIfNeeded()
            expected = runOf(now)
        }

        private fun endRun() {
            assertTrue(count == 0L || letter != NOT_SENT, "the peer read $count bytes of no message")
            if (count > 0L) runs += letter to count
            count = 0L
        }
    }
}
