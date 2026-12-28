@file:OptIn(InternalIoApi::class)

package com.ditchoom.io.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.ByteLink
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LetGo
import com.ditchoom.io.LinkReads
import com.ditchoom.io.LinkWrites
import com.ditchoom.io.Portion
import com.ditchoom.io.Unclaimed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import kotlinx.coroutines.CompletableDeferred

/**
 * A [ByteLink] whose peer is the test, with no network, thread or clock: a wait follows the scheduler the test runs on. What
 * the peer sends is scripted ([peerSends], then one of [peerFinishes], [peerResets], [peerLoses]); what this side writes is
 * read back with [received]. The link behaves as the contract says: exactly one report per read, a sticky end, a read that
 * waits until the peer has something or the link is closed.
 */
@OptIn(ExperimentalSansIoApi::class)
class MemoryByteLink : ByteLink {
    private sealed interface Step {
        class Chunk(
            val bytes: ReadBuffer,
        ) : Step

        class Ends(
            val how: End,
        ) : Step
    }

    private val arrivals = Unclaimed<Step>()
    private var current: ReadBuffer = ReadBuffer.EMPTY_BUFFER
    private var ended: End? = null
    private val written = ArrayList<ReadBuffer>()
    private var writesEnd: End? = null
    private var gate: CompletableDeferred<Unit>? = null

    /** What [stop] was last called with, or null: the peer's view of whether we asked it to stop. */
    var stoppedWith: EndCode? = null
        private set

    /** Whether this side finished its direction ([finish]). */
    var finished: Boolean = false
        private set

    /** Whether [close] or [abort] ran. */
    var closed: Boolean = false
        private set

    override val info: LinkInfo get() = LinkInfo.ByteStream

    /** What the peer sends next, as one chunk (copied: the caller keeps [bytes]). */
    fun peerSends(bytes: ReadBuffer) {
        val copy = BufferFactory.managed().allocate(bytes.remaining().bytes)
        val at = bytes.position()
        copy.write(bytes)
        bytes.position(at)
        copy.resetForRead()
        arrivals.offer(Step.Chunk(copy))
    }

    /** What the peer sends next, as one chunk: [text] in UTF-8. */
    fun peerSends(text: String) {
        val bytes = BufferFactory.managed().allocate((text.length * MOST_UTF8_PER_CHAR).bytes)
        bytes.writeText(text)
        bytes.resetForRead()
        arrivals.offer(Step.Chunk(bytes))
    }

    /** After what was sent, the peer finishes in order: [End.PeerFinished]. */
    fun peerFinishes() {
        arrivals.offer(Step.Ends(End.PeerFinished))
    }

    /** After what was sent, the peer resets: reads and writes end [End.PeerReset]. */
    fun peerResets() {
        writesEnd = End.PeerReset(EndCode.None)
        arrivals.offer(Step.Ends(End.PeerReset(EndCode.None)))
    }

    /** After what was sent, the link is lost for [kind]: reads and writes end [End.Lost]. */
    fun peerLoses(kind: LossKind) {
        writesEnd = End.Lost(kind)
        arrivals.offer(Step.Ends(End.Lost(kind)))
    }

    /** Writes wait from now on, until [releaseWrites] or the link is closed. */
    fun holdWrites() {
        if (gate == null) gate = CompletableDeferred()
    }

    fun releaseWrites() {
        val held = gate
        gate = null // before the writers go on: one of them may hold the writes again
        held?.complete(Unit)
    }

    /** Everything written so far, as UTF-8 text. */
    fun received(): String {
        val total = written.sumOf { it.remaining() }
        val all = BufferFactory.managed().allocate(total.bytes)
        for (chunk in written) {
            val at = chunk.position()
            all.write(chunk)
            chunk.position(at)
        }
        all.resetForRead()
        return all.readText(total)
    }

    override suspend fun read(
        into: WriteBuffer,
        to: LinkReads,
    ) {
        ended?.let { return report(it, to) }
        if (!current.hasRemaining()) {
            // Closed by us, once nothing is left: the end of our own close.
            when (val step = arrivals.next({ it }, { Step.Ends(End.WeClosed(EndCode.None)) })) {
                is Step.Ends -> return report(step.how.also { ended = it }, to)
                is Step.Chunk -> current = step.bytes
            }
        }
        val count = minOf(into.remaining(), current.remaining())
        val limit = current.limit()
        current.setLimit(current.position() + count)
        into.write(current)
        current.setLimit(limit)
        to.bytes(count)
    }

    private fun report(
        end: End,
        to: LinkReads,
    ) = if (end === End.PeerFinished) to.finished() else to.ended(end)

    override suspend fun write(
        portion: Portion,
        to: LinkWrites,
    ) {
        gate?.await()
        (writesEnd ?: (if (closed) End.WeClosed(EndCode.None) else null))?.let { return to.ended(it) }
        while (portion.begin()) {
            val segment = portion.current
            val copy = BufferFactory.managed().allocate(segment.remaining().bytes)
            copy.write(segment)
            copy.resetForRead()
            written += copy
            portion.rest()
        }
        to.written()
    }

    /** A write that waits has read nothing yet, and reads a copy then. */
    override suspend fun letGo(portion: Portion): LetGo {
        portion.letGo()
        return LetGo.Now
    }

    override suspend fun finish(to: LinkWrites) {
        writesEnd?.let { return to.ended(it) }
        finished = true
        to.written()
    }

    override fun stop(code: EndCode) {
        stoppedWith = code
    }

    override suspend fun abort(code: EndCode) = close()

    override suspend fun close() {
        closed = true
        arrivals.close()
        releaseWrites()
    }

    private companion object {
        const val MOST_UTF8_PER_CHAR = 3
    }
}
