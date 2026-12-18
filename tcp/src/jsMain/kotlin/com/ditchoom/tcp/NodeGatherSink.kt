package com.ditchoom.tcp

import com.ditchoom.buffer.JsBuffer
import com.ditchoom.buffer.asUint8Array
import com.ditchoom.io.chunk.CancelledCaller
import com.ditchoom.io.chunk.GatherSink
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.PendingWrite
import com.ditchoom.transport.SocketClosedException
import org.khronos.webgl.Uint8Array

/**
 * A [PackingWriter]'s gathers on a Node `net.Socket`: several writes are `cork`ed, written and `uncork`ed, which Node
 * flushes as ONE `writev`; a lone write is written as it is. Measured without this: Node itself does not pack, since
 * libuv writes each chunk at once when the socket can take it (one `write(2)` per message at 64 writers in flight).
 *
 * Node holds views of the callers' own memory until it flushes them and cannot swap them for a copy, so a caller that was
 * cancelled, or whose deadline passed, with its bytes in flight tears the socket down ([closeLink]) and leaves once the flush
 * is over ([cancelledCaller]): part of the message may be out, but the link ends, so the peer never reads a later message after it.
 * A write still queued behind the gather in flight is taken back whole.
 */
internal class NodeGatherSink(
    private val socket: Socket,
    private val closeLink: () -> Unit,
) : GatherSink {
    lateinit var writer: PackingWriter

    /** `cork`, `uncork` and the error-reporting `write` overload, kept off the public `Socket` declaration. */
    private val node: dynamic = socket.asDynamic()

    /** Bytes of the gather in flight; one is in flight at a time. */
    private var inFlight = 0L

    /** The last chunk's flush: Node flushes in order, so every chunk of the gather is out. */
    private val flushed: (Any?) -> Unit = { error ->
        if (error == null) {
            writer.gatherDone(inFlight)
        } else {
            writer.gatherFailed(SocketClosedException.General("Write failed: $error"))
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
        writer.tally.osCall(count, total) // one uncork flushes the corked chunks as one writev
        if (count > 1) node.cork()
        w = first
        for (i in 0 until count) {
            if (i + 1 < count) {
                node.write(chunkOf(w))
                w = w.nextInBatch!!
            } else {
                node.write(chunkOf(w), flushed)
            }
        }
        if (count > 1) node.uncork()
    }

    /** A view of the write's unsent bytes (a bulk copy for a buffer that is not a [JsBuffer]), source unmoved. */
    private fun chunkOf(w: PendingWrite): Uint8Array = w.buffer.asUint8Array(w.unsentFrom, w.unsent)

    override fun takenCancelled() = closeLink()

    /** Node reads the caller's memory until the flush: the caller leaves when it is over. */
    override val cancelledCaller: CancelledCaller get() = CancelledCaller.WaitsForTheGather
}
