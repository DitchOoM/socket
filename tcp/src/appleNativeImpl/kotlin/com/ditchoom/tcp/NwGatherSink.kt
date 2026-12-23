package com.ditchoom.tcp

import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.io.chunk.PendingWrite
import com.ditchoom.tcp.nwhelpers.nw_helper_send_tcp_gather
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PeerProof
import com.ditchoom.transport.SocketOperation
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
import kotlin.concurrent.AtomicReference

/**
 * An [EarlySendSink]'s sends on an `nw_connection_t`: the writes' bytes are copied, in order, into one block and sent with
 * ONE `nw_connection_send` (the one copy a send always made here, now one per gather instead of one per write). The copy
 * happens before [send] returns, so the writers' buffers are theirs again at once, a cancelled caller's bytes are never
 * read after it returns and cancelling one in flight changes nothing. Positions are not moved here: the caller moves its
 * own on success. Network.framework's completion of each send is [EarlySendSink.completed].
 */
@OptIn(ExperimentalForeignApi::class, InternalSocketApi::class)
internal class NwGatherSink(
    private val connection: nw_connection_t,
    /** What the connection knows of its peer: the cell and not the connection, which a send in flight must not hold. */
    private val peer: AtomicReference<PeerProof>,
) : CopyingSend {
    lateinit var sink: EarlySendSink

    /** Buffers with no native address, held as NSData for the length of the copy. */
    private var held = arrayOfNulls<NSData>(0)

    private val completion: (Int, Int, String?) -> Unit = { domain, code, description ->
        sink.completed(
            if (domain != 0) {
                NWSocketWrapper.mapSocketException(
                    domain,
                    description,
                    WhileDialing.Not(SocketOperation.Write),
                    code,
                    peer = peer.value,
                )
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
            var w = first
            for (i in 0 until count) {
                pointers[i] = addressOf(i, w)
                lengths[i] = w.unsent.convert()
                if (i + 1 < count) w = w.nextInBatch!!
            }
            sink.writer.tally.osCall(count, total)
            sink.writer.tally.copied(total) // nw_helper_send_tcp_gather copies the gather into one block (D5: no hand-over yet)
            val answer = nw_helper_send_tcp_gather(connection, pointers, lengths, count, completion)
            held.fill(null)
            answer == 0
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
}
