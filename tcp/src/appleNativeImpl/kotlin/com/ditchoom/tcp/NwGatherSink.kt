package com.ditchoom.tcp

import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.withNativeAddress
import com.ditchoom.io.chunk.PendingWrite
import com.ditchoom.tcp.nwhelpers.nw_helper_send_tcp_gather
import com.ditchoom.transport.SocketOperation
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.set
import kotlinx.cinterop.toCPointer
import platform.Network.nw_connection_t
import platform.posix.size_tVar

/**
 * An [EarlySendSink]'s sends on an `nw_connection_t`: the writes' bytes are copied, in order, into one block and sent with
 * ONE `nw_connection_send` (the one copy a send always made here, now one per gather instead of one per write). The copy
 * happens before [send] returns, so the writers' buffers are theirs again at once, a cancelled caller's bytes are never
 * read after it returns and cancelling one in flight changes nothing. Positions are not moved here: the caller moves its
 * own on success. Network.framework's completion of each send is [EarlySendSink.completed].
 */
@OptIn(ExperimentalForeignApi::class)
internal class NwGatherSink(
    private val connection: nw_connection_t,
) : CopyingSend {
    lateinit var sink: EarlySendSink

    private val completion: (Int, Int, String?) -> Unit = { domain, code, description ->
        sink.completed(
            if (domain !=
                0
            ) {
                NWSocketWrapper.mapSocketException(domain, description, WhileDialing.Not(SocketOperation.Write), code)
            } else {
                null
            },
        )
    }

    override fun send(
        first: PendingWrite,
        count: Int,
        total: Long,
    ): Boolean =
        memScoped {
            val pointers = allocArray<CPointerVar<UByteVar>>(count)
            val lengths = allocArray<size_tVar>(count)
            sink.writer.tally.osCall(count, total)
            sink.writer.tally.copied(total) // nw_helper_send_tcp_gather copies the gather into one block (D5: no hand-over yet)
            gather(0, first, count, pointers, lengths) == 0
        }

    /**
     * Fills slot [i] with the write's address and goes on to the next, so that a buffer with no native address (a heap array) stays pinned
     * (or staged by the buffer library) until the one send has copied the lot: one copy for a heap buffer, none beside it.
     */
    private fun gather(
        i: Int,
        w: PendingWrite,
        count: Int,
        pointers: CPointer<CPointerVar<UByteVar>>,
        lengths: CPointer<size_tVar>,
    ): Int {
        lengths[i] = w.unsent.convert()
        val b = w.buffer
        val native = b.nativeMemoryAccess
        return if (native != null) {
            pointers[i] = (native.nativeAddress + w.unsentFrom).toCPointer()!!
            gatherNext(i, w, count, pointers, lengths)
        } else {
            // From the position: a write here is never partly sent (sent is 0).
            b.withNativeAddress { address, _ ->
                pointers[i] = address.toCPointer()!!
                gatherNext(i, w, count, pointers, lengths)
            }
        }
    }

    private fun gatherNext(
        i: Int,
        w: PendingWrite,
        count: Int,
        pointers: CPointer<CPointerVar<UByteVar>>,
        lengths: CPointer<size_tVar>,
    ): Int =
        if (i + 1 < count) {
            gather(i + 1, w.nextInBatch!!, count, pointers, lengths)
        } else {
            nw_helper_send_tcp_gather(connection, pointers, lengths, count, completion)
        }
}
