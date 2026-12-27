package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.asUint8Array
import com.ditchoom.buffer.bytes
import com.ditchoom.io.chunk.CancelledCaller
import com.ditchoom.io.chunk.GatherSink
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.PendingWrite
import com.ditchoom.transport.TransportException

/**
 * A [PackingWriter]'s gathers on a Node `net.Socket`: several writes are `cork`ed, written and `uncork`ed, which Node
 * flushes as ONE `writev`; a lone write is written as it is. Measured without this: Node itself does not pack, since
 * libuv writes each chunk at once when the socket can take it (one `write(2)` per message at 64 writers in flight).
 *
 * Node keeps a reference to the chunk it is given until the kernel took every byte (`socket.write` queues the view; the request
 * in libuv names it, and neither can be swapped for another chunk), so a view of the caller's own memory would be read after a
 * cancelled caller got it back. The gather is therefore handed a staging copy: one memory per connection, from the connection's
 * injected factory, reused by the next gather (one is in flight at a time, and Node flushes in order, so the last chunk's
 * callback frees all of it). A caller that gave up leaves at once ([cancelledCaller]), its message goes on from the copy whole,
 * and the link stays up; a deadline that passed still ends it. A peer that never reads holds only the copy, and the connection's
 * own close ends that. A write still queued behind the gather in flight is taken back whole.
 */
internal class NodeGatherSink(
    val socket: Socket,
    override val copies: BufferFactory,
    /** What an error Node gave a write means: the peer's reset, a lost link, a close of ours. */
    private val failure: (error: dynamic) -> TransportException,
    private val closeLink: () -> Unit,
) : GatherSink {
    lateinit var writer: PackingWriter

    /** `cork`, `uncork` and the error-reporting `write` overload, kept off the public `Socket` declaration. */
    private val node: dynamic = socket.asDynamic()

    /** The staging copy the gather in flight reads: grown (never shrunk) up to [STAGING_KEPT], then one per larger gather. */
    private var staging: PlatformBuffer? = null

    /** The memory of a gather larger than [STAGING_KEPT], made for it alone: given back when its last chunk is flushed. */
    private val oneOffs = ArrayList<PlatformBuffer>(1)

    /** Bytes of the gather in flight; one is in flight at a time. */
    private var inFlight = 0L

    /** The last chunk's flush: Node flushes in order, so every chunk of the gather is out. */
    private val flushed: (Any?) -> Unit = { error ->
        giveBackOneOffs()
        if (error == null) {
            writer.gatherDone(inFlight)
        } else {
            writer.gatherFailed(failure(error))
        }
    }

    override fun gather(
        first: PendingWrite,
        count: Int,
    ) {
        var total = 0L
        var w = first
        for (i in 0 until count) total += w.unsent.also { if (i + 1 < count) w = w.nextInBatch!! }
        inFlight = total
        val memory = stagingFor(total.toInt())
        var at = 0
        writer.tally.osCall(count, total) // one uncork flushes the corked chunks as one writev
        if (count > 1) node.cork()
        w = first
        for (i in 0 until count) {
            val length = w.unsent
            memory.set(at, w.buffer, w.unsentFrom, length)
            val chunk = memory.asUint8Array(at, length)
            at += length
            if (i + 1 < count) {
                node.write(chunk)
                w = w.nextInBatch!!
            } else {
                node.write(chunk, flushed)
            }
        }
        // A flush comes in a later turn of Node's: the gather is still this one.
        writer.gatherCopied()
        if (count > 1) node.uncork()
    }

    /** Room for [total] bytes: the connection's own staging memory when it fits, else memory for this gather alone. */
    private fun stagingFor(total: Int): PlatformBuffer {
        val kept = staging
        if (kept != null && kept.capacity >= total) return kept
        if (total > STAGING_KEPT) return copies.allocate(total.bytes).also { oneOffs.add(it) }
        var size = STAGING_FIRST
        while (size < total) size = size shl 1
        // No gather is in flight while the next one is staged, so nothing reads the smaller copy any more.
        kept?.freeNativeMemory()
        return copies.allocate(size.bytes).also { staging = it }
    }

    /**
     * The socket is destroyed: Node cancels what it still queued and reads none of it any more, so the connection's staging memory (and a
     * gather's own, if its flush never came) goes back to the factory it came from.
     */
    fun release() {
        giveBackOneOffs()
        staging?.freeNativeMemory()
        staging = null
    }

    private fun giveBackOneOffs() {
        oneOffs.forEach { it.freeNativeMemory() }
        oneOffs.clear()
    }

    override fun takenCancelled() = closeLink()

    /** The gather reads the staging copy, never the caller's memory: a caller that gave up leaves at once. */
    override val cancelledCaller: CancelledCaller get() = CancelledCaller.Leaves

    private companion object {
        const val STAGING_FIRST = 1024
        const val STAGING_KEPT = 64 * 1024
    }
}
