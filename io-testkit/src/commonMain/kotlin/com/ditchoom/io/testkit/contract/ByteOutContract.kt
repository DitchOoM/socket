@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.io.testkit.contract

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.foreignByteSegments
import com.ditchoom.buffer.use
import com.ditchoom.buffer.writeText
import com.ditchoom.io.ByteOut
import com.ditchoom.io.Deadline
import com.ditchoom.io.Extent
import com.ditchoom.io.Lent
import com.ditchoom.io.copy
import com.ditchoom.io.forwardTo
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.MemoryByteIn
import com.ditchoom.io.testkit.edge.PayloadKind
import com.ditchoom.io.write
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Clock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What every [ByteOut] does with the bytes it is lent, whatever carries them: a socket, a stream, the content of a request or an answer, a
 * file. Whoever reads the position of a buffer after a write relies on it: `copy` counts by it, and lends again what is left behind it.
 *
 * - A write that went leaves nothing: the position is at the limit, for each kind of memory and each size, an empty buffer included.
 * - One that failed or was cancelled leaves the position somewhere from where it was to the limit, and never behind a byte that was not
 *   handed over; where nothing of it could go, it is where it was.
 * - The limit and the bytes are never changed, nor is anything of the buffer outside its window sent.
 * - Once a write returned, whatever it came to, the buffer is its owner's: what is put into it then never goes out, however late the other side
 *   reads.
 * - A write is bounded by the policy of its call, for as long as it waits and whatever the sink's own policy is; one of which nothing went says
 *   [DeadlinePassed] and leaves the sink to be written on.
 * - `copy`, `forwardTo` and `readEach { write(this) }` move every byte once, and `copy` counts what it moved.
 *
 * [BidiStreamContract] runs all of it for a stream. For any other sink a test calls the rows with a fresh [out], and compares what its other
 * side got with the text a row answers; the other side must read while the row runs. A write that stops part way is [writeMessage]'s to judge,
 * which every row of [WholeMessages] sends with.
 */
class ByteOutContract(
    private val out: ByteOut,
) {
    /** Lends every kind of memory in several sizes, with a bound and without, then a group of buffers and a write in pieces. */
    suspend fun everyWriteLeavesItsBufferAtItsLimit(): String {
        val sent = StringBuilder()
        for (policy in listOf(Deadline.UntilClosed, Deadline.Within(1.minutes))) {
            for (kind in PayloadKind.entries) {
                for (size in SIZES) {
                    val text = marked(size, from = sent.length)
                    val lent = "a write of $size bytes of $kind, $policy"
                    window(kind, text) { bytes, first ->
                        out.write(bytes, policy).went(lent)
                        assertEquals(first + size, bytes.position(), "$lent: the position is at the limit")
                        unchanged(bytes, first, text, lent)
                    }
                    sent.append(text)
                }
            }
            val group = marked(GROUPED, from = sent.length)
            BufferFactory.Default.allocate(GROUPED.bytes).use { whole ->
                whole.writeText(group)
                whole.resetForRead()
                val each = GROUPED / GROUP
                out.write(foreignByteSegments(List(GROUP) { whole.slice(it * each, each, whole.byteOrder) }) { }, policy).went("a group")
                unchanged(whole, 0, group, "a group of $GROUP buffers")
            }
            sent.append(group)
            val pieces = List(PIECES) { marked(PIECE, from = sent.length + it * PIECE) }
            out.write(policy) { for (piece in pieces) writeText(piece) }.went("a write in pieces")
            pieces.forEach(sent::append)
        }
        return sent.toString()
    }

    /** Copies of an empty source, of one chunk and of several, whole and in extents that stop inside a chunk; then the other two ways to pass bytes on. */
    suspend fun everyCopyMovesEachByteOnce(): String {
        val sent = StringBuilder()
        for (sizes in listOf(emptyList(), listOf(LARGE), listOf(1, LARGE, 0, 5))) {
            for (extent in listOf<Extent>(Extent.ToEnd, Extent.Bytes(STEP.bytes))) {
                val (from, text) = source(sizes, sent.length)
                var moved = 0L
                while (true) {
                    val now = copy(from, out, extent).fold({ it }, { throw AssertionError("a copy of $sizes failed: $it") }).inWholeBytes
                    moved += now
                    if (extent == Extent.ToEnd || now < STEP) break
                }
                assertEquals(text.length.toLong(), moved, "what copies of $sizes counted, $extent each")
                sent.append(text)
            }
        }
        val (forwarded, first) = source(listOf(3, LARGE), sent.length)
        while (true) {
            val why = forwarded.forwardTo(out).fold({ null }, { it }) ?: continue
            assertSame(End.PeerFinished, why, "how the forwarded source ended")
            break
        }
        sent.append(first)
        val (echoed, second) = source(listOf(LARGE, 3), sent.length)
        assertSame(End.PeerFinished, echoed.readEach { out.write(this).went("an echo") }, "how the echoed source ended")
        return sent.append(second).toString()
    }

    /** [out] is over, by [com.ditchoom.io.SendStream.closeWrite], a reset or a close: a write takes nothing and says so. */
    suspend fun aWriteThatIsRefusedLeavesItsBufferAsItWas() {
        for (policy in listOf(Deadline.UntilClosed, Deadline.Within(1.minutes))) {
            for (kind in PayloadKind.entries) {
                val text = marked(PIECE, from = 0)
                window(kind, text) { bytes, first ->
                    out.write(bytes, policy).failureOrFail()
                    assertEquals(first, bytes.position(), "a refused write of $kind, $policy: nothing was sent, so nothing is moved")
                    unchanged(bytes, first, text, "a refused write of $kind")
                }
            }
        }
    }

    /**
     * The other side reads nothing yet: one buffer of [LENT] bytes is lent again and again until a write gives up as [how] says, or [MOST_LENT]
     * bytes went to a sink that holds them all, and is written over each time a write returned. What the other side reads afterwards is
     * [strangeBytesOf]'s to judge.
     */
    suspend fun everyBufferIsItsOwnersOnceItsWriteReturned(how: GivesUp) {
        BufferFactory.Default.allocate(LENT.bytes).use { bytes ->
            repeat(MOST_LENT / LENT) {
                bytes.filledWith(LENT_BYTES)
                val went =
                    when (how) {
                        GivesUp.AtItsBound -> out.write(bytes, Deadline.Within(PATIENCE)).fold({ true }, { false })
                        GivesUp.Cancelled ->
                            withTimeoutOrNull(PATIENCE) {
                                out.write(bytes, Deadline.UntilClosed).fold({ true }, { false })
                            } == true
                    }
                bytes.filledWith(OWNERS_BYTES)
                if (!went) return
            }
        }
    }

    private fun PlatformBuffer.filledWith(eight: Long) {
        resetForWrite()
        repeat(LENT / Long.SIZE_BYTES) { writeLong(eight) }
        resetForRead()
    }

    /**
     * The other side takes nothing until this returns, and [clock] is the one the sink counts its bounds on, a virtual one. Fills what the sink
     * and the other side hold, then makes writes and a [copy] whose bounds pass: each answers its own bound, after that time and not another,
     * and has lent its bytes in vain. The sink goes on: the text answered is what went, and what the sink is given next follows it. What is held
     * must be a whole number of [HELD] bytes, so that no write goes in part.
     */
    suspend fun aBoundThatPassesIsTheCallsOwn(clock: Clock): String {
        val sent = StringBuilder()
        var writes = 0
        while (true) {
            assertTrue(writes++ < MOST_HELD, "a sink nobody reads from took $MOST_HELD writes")
            val text = marked(HELD, from = sent.length)
            if (boundedWrite(text, 3.seconds, clock) == BoundedWrite.Passed) break
            sent.append(text)
        }
        for (bound in listOf(7.seconds, 2.seconds)) {
            assertEquals(
                BoundedWrite.Passed,
                boundedWrite(marked(HELD, from = sent.length), bound, clock),
                "a write that found no room before",
            )
        }
        val (from, _) = source(listOf(HELD), sent.length)
        val asked = clock.now()
        passed(copy(from, out, policy = Deadline.Within(5.seconds)), 5.seconds, clock, asked.raw, "a copy")
        return sent.toString()
    }

    private enum class BoundedWrite { Went, Passed }

    /** One write of [text] within [bound], which went or whose bound passed: any other answer fails. */
    private suspend fun boundedWrite(
        text: String,
        bound: Duration,
        clock: Clock,
    ): BoundedWrite {
        var came = BoundedWrite.Went
        window(PayloadKind.entries.first(), text) { bytes, first ->
            val asked = clock.now()
            val answer = out.write(bytes, Deadline.Within(bound))
            if (answer.fold({ false }, { true })) {
                came = BoundedWrite.Passed
                passed(answer, bound, clock, asked.raw, "a write")
                assertEquals(first, bytes.position(), "a write whose bound passed before a byte of it went: nothing is moved")
                unchanged(bytes, first, text, "a write whose bound passed")
            }
        }
        return came
    }

    private fun passed(
        answer: Outcome<*, *>,
        bound: Duration,
        clock: Clock,
        asked: Long,
        what: String,
    ) {
        val waited = (clock.now().raw - asked).nanoseconds
        val why: Failure = answer.fold({ fail("$what went to a peer that takes nothing") }, { it })
        assertTrue(why is DeadlinePassed, "$what within $bound that found no room answers its bound, not $why (after $waited)")
        assertEquals(bound, waited, "how long $what within $bound waited")
    }

    /** Lends [text] inside a larger buffer of [kind]; what is around it is nobody's to send. */
    private suspend fun window(
        kind: PayloadKind,
        text: String,
        use: suspend (bytes: ReadBuffer, first: Int) -> Unit,
    ) = kind.lend("<$text>".encodeToByteArray()) { bytes ->
        bytes.position(1)
        bytes.setLimit(1 + text.length)
        use(bytes, 1)
    }

    private fun unchanged(
        bytes: ReadBuffer,
        first: Int,
        text: String,
        what: String,
    ) {
        assertEquals(first + text.length, bytes.limit(), "$what: the limit is where it was")
        for (at in text.indices) {
            if (bytes[first + at] != text[at].code.toByte()) throw AssertionError("$what: byte $at was changed")
        }
    }

    private fun source(
        sizes: List<Int>,
        from: Int,
    ): Pair<MemoryByteIn, String> {
        val source = MemoryByteIn()
        val text = StringBuilder()
        for (size in sizes) {
            val chunk = marked(size, from + text.length)
            val bytes = BufferFactory.managed().allocate(maxOf(size, 1).bytes)
            bytes.writeText(chunk)
            bytes.resetForRead()
            source.sends(bytes)
            text.append(chunk)
        }
        source.finish()
        return source to text.toString()
    }

    private fun Outcome<Unit, Failure>.went(what: String) = fold({ }, { throw AssertionError("$what failed: $it") })

    internal companion object {
        /** How many of the bytes [read] lends were not lent by [everyBufferIsItsOwnersOnceItsWriteReturned]. */
        fun strangeBytesOf(read: Lent): Int {
            var strange = 0
            // per-byte: eight at a time, and each is compared here.
            while (read.remaining > 0) {
                if (read.remaining >= Long.SIZE_BYTES) {
                    if (read.readLong() != LENT_BYTES) strange += Long.SIZE_BYTES
                } else if (read.readByte() != LENT_BYTES.toByte()) {
                    strange++
                }
            }
            return strange
        }

        /** Every byte the same, so that a read may begin anywhere. */
        private const val LENT_BYTES = 0x6161616161616161L
        private const val OWNERS_BYTES = 0x5A5A5A5A5A5A5A5AL
        private const val LENT = 16 * 1024

        /** More than a loopback connection holds of what nobody reads. */
        private const val MOST_LENT = 8 * 1024 * 1024

        /** A write to a peer that reads nothing waits for ever: any bound shows it, and one that came too soon proves the same. */
        private val PATIENCE = 200.milliseconds

        /** None, one, few, and more than one frame or record of any carrier holds. */
        val SIZES = listOf(0, 1, 700, 20_000)
        const val LARGE = 20_000

        /** What one bounded copy moves: it stops inside a chunk of [LARGE]. */
        const val STEP = 7_000L
        const val GROUP = 3
        const val GROUPED = 3_000
        const val PIECES = 4
        const val PIECE = 500

        /** What one write of [aBoundThatPassesIsTheCallsOwn] lends: the least a frame of HTTP/2 or HTTP/3 carries whole. */
        const val HELD = 16 * 1024

        /** More writes of [HELD] than any sink holds for a peer that reads nothing. */
        const val MOST_HELD = 1024
    }
}

/** How a write to a peer that reads nothing gives up. */
enum class GivesUp { AtItsBound, Cancelled }

/** [size] characters that say where in the whole they are ([from] on), so a byte that is missing, doubled or moved is seen. */
internal fun marked(
    size: Int,
    from: Int,
): String =
    buildString(size + MARK) {
        while (length < size) append(((from + length) % MARKS + MARKS).toString()).append(' ')
        setLength(size)
    }

private const val MARKS = 1_000_000
private const val MARK = 8
