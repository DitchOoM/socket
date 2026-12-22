package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.asUint8Array
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.chunk.CancelledCaller
import com.ditchoom.io.chunk.GatherSink
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.PendingWrite
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.PlatformDetail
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
    private val socket: Socket,
    override val copies: BufferFactory,
    private val closeLink: () -> Unit,
) : GatherSink {
    lateinit var writer: PackingWriter

    /** `cork`, `uncork` and the error-reporting `write` overload, kept off the public `Socket` declaration. */
    private val node: dynamic = socket.asDynamic()

    /** The staging copy the gather in flight reads: grown (never shrunk) up to [STAGING_KEPT], then one per larger gather ([alone]). */
    private var staging: PlatformBuffer? = null

    /** The memory of a gather in flight that is too large for [staging]: given back once it is out. */
    private var alone: PlatformBuffer? = null

    private enum class Gather { None, InFlight }

    private enum class Life { Open, Over }

    private var gather = Gather.None
    private var life = Life.Open

    /** Bytes of the gather in flight; one is in flight at a time. */
    private var inFlight = 0L

    /** The last chunk's flush: Node flushes in order, so every chunk of the gather is out. */
    private val flushed: (Any?) -> Unit = { error ->
        // Node reads none of it any more, whether it went out or the socket is gone. Before the writer is told, which may gather again at once.
        gather = Gather.None
        alone?.freeIfNeeded()
        alone = null
        if (life == Life.Over) letGo()
        if (error == null) {
            writer.gatherDone(inFlight)
        } else {
            writer.gatherFailed(TransportException(ClosedFault.Platform(PlatformDetail.Text(error.toString()))))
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
        gather = Gather.InFlight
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
        if (count > 1) node.uncork()
    }

    /** Room for [total] bytes: the connection's own staging memory when it fits, else memory for this gather alone. */
    private fun stagingFor(total: Int): PlatformBuffer {
        val kept = staging
        if (kept != null && kept.capacity >= total) return kept
        if (total > STAGING_KEPT) return copies.allocate(total.bytes).also { alone = it }
        var size = STAGING_FIRST
        while (size < total) size = size shl 1
        letGo()
        return copies.allocate(size.bytes).also { staging = it }
    }

    /** The connection is over: what it staged in goes back to its factory, after the gather in flight. */
    fun end() {
        life = Life.Over
        if (gather == Gather.None) letGo()
    }

    private fun letGo() {
        staging?.freeIfNeeded()
        staging = null
    }

    override fun takenCancelled() = closeLink()

    /** The gather reads the staging copy, never the caller's memory: a caller that gave up leaves at once. */
    override val cancelledCaller: CancelledCaller get() = CancelledCaller.Leaves

    private companion object {
        const val STAGING_FIRST = 1024
        const val STAGING_KEPT = 64 * 1024
    }
}
