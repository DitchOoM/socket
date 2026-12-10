package com.ditchoom.tcp

import com.ditchoom.buffer.JsBuffer
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.transport.SocketClosedException
import com.ditchoom.transport.io.GatherSink
import com.ditchoom.transport.io.PackingWriter
import com.ditchoom.transport.io.PendingWrite
import org.khronos.webgl.Uint8Array
import org.khronos.webgl.set

/**
 * A [PackingWriter]'s gathers on a Node `net.Socket`: several writes are `cork`ed, written and `uncork`ed, which Node
 * flushes as ONE `writev`; a lone write is written as it is. Measured without this: Node itself does not pack, since
 * libuv writes each chunk at once when the socket can take it (one `write(2)` per message at 64 writers in flight).
 *
 * Node holds views of the callers' own memory until it flushes them, so a cancelled caller whose bytes are in flight
 * tears the socket down ([closeLink]), as a cancelled write always did here.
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

    /** A view of the write's unsent bytes; a buffer that is not a [JsBuffer] is copied by index, source unmoved. */
    private fun chunkOf(w: PendingWrite): Uint8Array {
        val unwrapped = w.buffer.unwrapFully()
        if (unwrapped is JsBuffer) {
            val array = unwrapped.buffer
            return Uint8Array(array.buffer, array.byteOffset + w.unsentFrom, w.unsent)
        }
        val start = w.unsentFrom
        return Uint8Array(w.unsent).also { staged ->
            for (i in 0 until w.unsent) staged[i] = w.buffer[start + i]
        }
    }

    override fun takenCancelled() = closeLink()
}
