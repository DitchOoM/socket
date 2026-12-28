@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.io.testkit.contract

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.foreignByteSegments
import com.ditchoom.buffer.use
import com.ditchoom.buffer.writeText
import com.ditchoom.io.ByteOut
import com.ditchoom.io.Deadline
import com.ditchoom.io.Extent
import com.ditchoom.io.copy
import com.ditchoom.io.forwardTo
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.MemoryByteIn
import com.ditchoom.io.testkit.edge.PayloadKind
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.minutes

/**
 * What every [ByteOut] does with the bytes it is lent, whatever carries them: a socket, a stream, the content of a request or an answer, a
 * file. Whoever reads the position of a buffer after a write relies on it: `copy` counts by it, and lends again what is left behind it.
 *
 * - A write that went leaves nothing: the position is at the limit, for each kind of memory and each size, an empty buffer included.
 * - One that failed or was cancelled leaves the position somewhere from where it was to the limit, and never behind a byte that was not
 *   handed over; where nothing of it could go, it is where it was.
 * - The limit and the bytes are never changed, nor is anything of the buffer outside its window sent.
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

    private fun Outcome<Unit>.went(what: String) = fold({ }, { throw AssertionError("$what failed: $it") })

    private companion object {
        /** None, one, few, and more than one frame or record of any carrier holds. */
        val SIZES = listOf(0, 1, 700, 20_000)
        const val LARGE = 20_000

        /** What one bounded copy moves: it stops inside a chunk of [LARGE]. */
        const val STEP = 7_000L
        const val GROUP = 3
        const val GROUPED = 3_000
        const val PIECES = 4
        const val PIECE = 500
    }
}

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
