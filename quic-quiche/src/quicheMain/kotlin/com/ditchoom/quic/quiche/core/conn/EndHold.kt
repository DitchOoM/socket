package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.stream.HeldFor
import com.ditchoom.quic.quiche.core.stream.ReadChunk
import com.ditchoom.quic.quiche.core.stream.StreamIo
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.ReadAddress

/**
 * Reads out everything quiche holds for one stream at the end, up to the peer's FIN or reset (with its code), as [Rested] pieces. The
 * memory of the connection's injected factory they are read through goes back at once. Inside, at the end only; allocates.
 */
internal class EndHold(
    private val io: StreamIo,
    private val factory: BufferFactory,
) {
    fun stream(
        id: QuicStreamId,
        heldFor: HeldFor,
    ): HeldStream {
        val bytes = RestedRun()
        return HeldStream(bytes, readOut(id, bytes), factory, heldFor)
    }

    private fun readOut(
        id: QuicStreamId,
        bytes: RestedRun,
    ): HeldEnd {
        val through = factory.allocate(ReadChunk.MAX_BYTES.bytes)
        try {
            val address =
                when (val at = NativeBytes.addressOf(through)) {
                    is ReadAddress.At -> at.address
                    is ReadAddress.NotAddressable -> return HeldEnd.Open
                }
            while (true) {
                val step = io.recv(id, address, ReadChunk.MAX_BYTES)
                val read = step.fold(more = { it }, last = { it }, nothingYet = { 0 }, gone = { 0 }, reset = { 0 }, error = { 0 })
                if (read > 0) bytes.add(Rested.of(through, 0, read))
                step.fold(
                    more = { if (it == 0) return HeldEnd.Open },
                    last = { return HeldEnd.Finished },
                    nothingYet = { return HeldEnd.Open },
                    gone = { return HeldEnd.Open },
                    reset = { code -> return HeldEnd.Reset(code) },
                    error = { return HeldEnd.Open },
                )
            }
        } finally {
            through.freeNativeMemory()
        }
    }
}
