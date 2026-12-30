package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.StreamRecvStep
import com.ditchoom.quic.quiche.core.conn.HeldLend
import com.ditchoom.quic.quiche.core.conn.HeldOver
import com.ditchoom.quic.quiche.core.conn.HeldTake
import com.ditchoom.quic.quiche.core.stream.StreamBytes
import com.ditchoom.quic.quiche.core.udp.NativeBytes

/** What the connection's end kept of [stream], as a reader inside a lane takes it: one copy more than a live read. */
internal class KeptAfterEnd(
    private val edge: EdgeState,
    private val stream: QuicStreamId,
) : StreamBytes {
    override fun take(
        address: Long,
        room: Int,
    ): StreamRecvStep =
        when (val held = edge.lend(stream, 1)) {
            is HeldTake.Bytes -> {
                val bytes = held.buffer
                val count = minOf(room, bytes.remaining())
                val from = bytes.position()
                NativeBytes.addressing(bytes, { NativeBytes.copy(it + from, address, count) }, {
                    edge.heldDone(stream, bytes, Unread.Dropped)
                    notNative(bytes)
                })
                bytes.position(from + count)
                edge.heldDone(stream, bytes, Unread.Kept)
                StreamRecvStep.data(count, fin = false)
            }
            is HeldOver.Finished -> StreamRecvStep.data(0, fin = true)
            is HeldOver.Reset -> StreamRecvStep.reset(held.code)
            is HeldOver.Closed, is HeldTake.Busy, is HeldLend.Short -> StreamRecvStep.Gone
        }
}
