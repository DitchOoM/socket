package com.ditchoom.tcp

import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.tcp.nwhelpers.nw_helper_send_tcp_gather
import com.ditchoom.transport.SocketIOException
import com.ditchoom.transport.io.GatherSink
import com.ditchoom.transport.io.PackingWriter
import com.ditchoom.transport.io.PendingWrite
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.toCPointer
import platform.Foundation.NSData
import platform.Network.nw_connection_t
import platform.posix.size_tVar

/**
 * A [PackingWriter]'s gathers on an `nw_connection_t`: the writes' bytes are copied, in order, into one block and
 * sent with ONE `nw_connection_send` (the one copy a send always made here, now one per gather instead of one per
 * write). The copy happens before [gather] returns, so a cancelled caller's bytes are never read after it returns and
 * cancelling one in flight changes nothing. Positions are not moved here: the caller moves its own on success.
 */
@OptIn(ExperimentalForeignApi::class)
internal class NwGatherSink(
    private val connection: nw_connection_t,
) : GatherSink {
    lateinit var writer: PackingWriter

    /** Buffers with no native address, held as NSData for the length of the copy. */
    private var held = arrayOfNulls<NSData>(0)

    /** Bytes of the gather in flight; one is in flight at a time. */
    private var inFlight = 0L

    private val completion: (Int, Int, String?) -> Unit = { domain, code, description ->
        if (domain != 0) {
            writer.gatherFailed(NWSocketWrapper.mapSocketException(domain, description, errorCode = code))
        } else {
            writer.gatherDone(inFlight)
        }
    }

    override fun gather(
        first: PendingWrite,
        count: Int,
    ) {
        var total = 0L
        val started =
            memScoped {
                val pointers = allocArray<CPointerVar<UByteVar>>(count)
                val lengths = allocArray<size_tVar>(count)
                var w = first
                for (i in 0 until count) {
                    val length = w.unsent
                    pointers[i] = addressOf(i, w)
                    lengths[i] = length.convert()
                    total += length
                    if (i + 1 < count) w = w.nextInBatch!!
                }
                inFlight = total
                val answer = nw_helper_send_tcp_gather(connection, pointers, lengths, count, completion)
                held.fill(null)
                answer == 0
            }
        if (!started) writer.gatherFailed(SocketIOException("Could not allocate a $total-byte send"))
    }

    private fun addressOf(
        i: Int,
        w: PendingWrite,
    ): CPointer<UByteVar> {
        val b = w.buffer
        val native = b.nativeMemoryAccess
        if (native != null) return (native.nativeAddress + w.unsentFrom).toCPointer()!!
        if (held.size <= i) held = held.copyOf(maxOf(i + 1, held.size * 2))
        val data = b.toNSData() // from the position; a write here is never partly sent (sent is 0)
        held[i] = data
        return data.bytes!!.reinterpret()
    }

    override fun takenCancelled() = Unit
}
