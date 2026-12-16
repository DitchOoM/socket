package com.ditchoom.transport

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.ByteIn
import com.ditchoom.io.Deadline
import com.ditchoom.io.Lent
import com.ditchoom.io.read
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** A way to take bytes from a link. */
internal enum class Take { Read, ReadNone, ReadAtLeast, Skip, Copy, Receive, Owned, Throw, Deadline, Cancel, CancelReceive }

/** The link a [ByteVerbsModel] takes from, and its far end. */
internal interface ModelLink {
    val input: ByteIn

    val takes: List<Take>

    suspend fun send(text: String)

    /** The far end sends no more. */
    suspend fun end()

    /** The next chunk by the deprecated owned read, empty at the end. */
    suspend fun owned(): ReadBuffer

    /** The test is done with the link: what its reads still hold goes back. */
    fun close() = Unit
}

/**
 * Random messages, cut into random chunks that arrive at random times, taken by a random mix of every way to take them:
 * reads that use all, some or none of what they get, skips, copies, receives, the deprecated read, blocks that throw, waits
 * cut short by a deadline or a cancel. Every byte is seen exactly once, in order, and no block that used nothing runs again
 * on the same bytes.
 */
@OptIn(InternalSocketApi::class)
internal class ByteVerbsModel(
    private val random: Random,
    private val link: ModelLink,
) {
    private val frames = List(random.nextInt(1, 12)) { framed("m".repeat(random.nextInt(40)) + it) }
    private val wire = frames.joinToString("")
    private val starts = frames.runningFold(0) { at, frame -> at + frame.length }
    private val input = link.input

    /** Bytes of [wire] seen so far. */
    private var at = 0

    /** Bytes the last block left without using any; 0 once some were. */
    private var ignored = 0
    private var ended = false

    /** A read answered the end over bytes that blocks left twice: only the owned read takes them, and this link has none. */
    private var refused = false

    /** Runs it, the sender in its caller's thread, and counts each way that took bytes in [taken]. */
    suspend fun check(taken: MutableMap<Take, Int>) =
        coroutineScope {
            val feeding = launch { feed() }
            takeAll(taken)
            feeding.join()
        }

    private suspend fun takeAll(taken: MutableMap<Take, Int>) {
        var steps = 0
        while (at < wire.length && !refused) {
            check(steps++ < MOST_STEPS) { "stuck at $at of ${wire.length}" }
            val take = link.takes.random(random)
            if (step(take)) taken[take] = (taken[take] ?: 0) + 1
        }
        if (refused) return
        assertEquals(End.PeerFinished, input.read { error("more than was sent") }.failure())
        assertEquals(wire.length, at)
    }

    private suspend fun feed() {
        var sent = 0
        while (sent < wire.length) {
            if (random.nextInt(3) > 0) delay(random.nextLong(0, 4))
            val size = random.nextInt(1, minOf(CHUNK, wire.length - sent) + 1)
            link.send(wire.substring(sent, sent + size))
            sent += size
        }
        delay(random.nextLong(0, 4))
        ended = true
        link.end()
    }

    private fun <R> com.ditchoom.outcome.Outcome<R>.failure(): Failure = fold({ error("succeeded: $it") }, { it })

    /** The block's bytes are the next ones, and new when the last block used none. */
    private fun look(
        bytes: Lent,
        atLeast: Int = 1,
    ) {
        assertTrue(bytes.remaining >= atLeast)
        assertTrue(bytes.remaining > ignored || ended, "run again on the same ${bytes.remaining} bytes")
        for (i in 0 until bytes.remaining) assertEquals(wire[at + i].code, bytes[i].toInt() and 0xFF, "byte ${at + i}")
    }

    private fun used(
        count: Int,
        of: Int,
    ) {
        at += count
        ignored = if (count == 0) of else 0
    }

    private fun use(
        bytes: Lent,
        count: Int,
    ) {
        val had = bytes.remaining
        repeat(count) { bytes.readByte() }
        used(count, had)
    }

    /** Whether [take] took bytes, or did what it is for. */
    private suspend fun step(take: Take): Boolean =
        when (take) {
            Take.Read -> read { use(it, random.nextInt(1, it.remaining + 1)) }
            Take.ReadNone -> read { use(it, 0) }
            Take.ReadAtLeast -> {
                val atLeast = random.nextInt(1, 20)
                read(atLeast) { use(it, random.nextInt(0, it.remaining + 1)) }
            }
            Take.Skip ->
                read {
                    used(it.remaining, it.remaining)
                    it.skip()
                }
            Take.Copy ->
                read {
                    used(it.remaining, it.remaining)
                    // The copy is the caller's: given back at once, as a caller's must be.
                    it.copy().freeNativeMemory()
                }
            Take.Receive -> receive()
            Take.Owned -> owned()
            Take.Throw -> throwing()
            Take.Deadline -> bounded(Deadline.Within(random.nextInt(0, 3).milliseconds)) { use(it, it.remaining) }
            Take.Cancel -> withTimeoutOrNull(random.nextLong(1, 4)) { read { use(it, 1) } } == null
            Take.CancelReceive -> withTimeoutOrNull(random.nextLong(1, 4)) { receive() } == null
        }

    private suspend fun read(
        atLeast: Int = 1,
        block: (Lent) -> Unit,
    ): Boolean = bounded(Deadline.UntilClosed, atLeast, block)

    private suspend fun bounded(
        policy: Deadline,
        atLeast: Int = 1,
        block: (Lent) -> Unit,
    ): Boolean =
        input
            .read(policy, atLeast) {
                look(this, atLeast)
                block(this)
            }.fold({ true }, { failed(it, policy) })

    /** No block ran: a deadline passed, or the link ended under bytes that only another verb takes. */
    private fun failed(
        why: Failure,
        policy: Deadline,
    ): Boolean {
        if (why is DeadlinePassed) check(policy != Deadline.UntilClosed) else assertEquals(End.PeerFinished, why)
        if (why is End && ignored > 0 && Take.Owned !in link.takes) refused = true
        return why is DeadlinePassed
    }

    private suspend fun receive(): Boolean {
        val frame = starts.indexOf(at)
        if (frame < 0) return false
        val text = input.read(TextCodec) { text: String -> text.also { used(frames[frame].length, 0) } }
        assertEquals(frames[frame].drop(2), text.fold({ it }, { error("failed: $it") }))
        return true
    }

    private suspend fun owned(): Boolean {
        val bytes = link.owned()
        try {
            val size = bytes.remaining()
            repeat(size) { assertEquals(wire[at + it].code, bytes.readByte().toInt() and 0xFF, "byte ${at + it}") }
            if (size > 0) used(size, size)
            return size > 0
        } finally {
            // An owned read's buffer is the caller's to give back.
            bytes.freeIfNeeded()
        }
    }

    private suspend fun throwing(): Boolean =
        try {
            read {
                val some = random.nextInt(0, it.remaining + 1)
                use(it, some)
                ignored = 0
                throw RefusedText()
            }
        } catch (_: RefusedText) {
            true
        }
}

private const val CHUNK = 30
private const val MOST_STEPS = 20_000
