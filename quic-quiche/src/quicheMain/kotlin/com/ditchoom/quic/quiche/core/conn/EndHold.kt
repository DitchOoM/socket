package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.stream.ReadChunk
import com.ditchoom.quic.quiche.core.stream.StreamIo
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.ReadAddress

/**
 * Reads out everything quiche holds for one stream at the end, up to the peer's FIN or reset (with its code), into buffers of the
 * connection's injected factory. Inside, at the end only; allocates.
 */
internal class EndHold(
    private val io: StreamIo,
    private val factory: BufferFactory,
) {
    fun stream(id: QuicStreamId): HeldStream {
        val chunks = ArrayList<PlatformBuffer>()
        var returned = false
        try {
            return readOut(id, chunks).also { returned = true }
        } finally {
            // An allocation that threw (an Error included) leaves the chunks already read for nobody: give them back.
            if (!returned) chunks.forEach { it.freeNativeMemory() }
        }
    }

    private fun readOut(
        id: QuicStreamId,
        chunks: ArrayList<PlatformBuffer>,
    ): HeldStream {
        while (true) {
            // The chunk is the list's from the moment it is made: whatever throws after this, [stream] gives the list back.
            val chunk = factory.allocate(ReadChunk.MAX_BYTES.bytes)
            chunks.add(chunk)
            val address =
                when (val at = NativeBytes.addressOf(chunk)) {
                    is ReadAddress.At -> at.address
                    is ReadAddress.NotAddressable -> {
                        chunks.removeAt(chunks.lastIndex).freeNativeMemory()
                        return HeldStream(chunks, HeldEnd.Open)
                    }
                }
            val step = io.recv(id, address, ReadChunk.MAX_BYTES)
            val read = step.fold(more = { it }, last = { it }, nothingYet = { 0 }, gone = { 0 }, reset = { 0 }, error = { 0 })
            if (read > 0) {
                chunk.position(0)
                chunk.setLimit(read)
            } else {
                chunks.removeAt(chunks.lastIndex).freeNativeMemory()
            }
            step.fold(
                more = { if (it == 0) return HeldStream(chunks, HeldEnd.Open) },
                last = { return HeldStream(chunks, HeldEnd.Finished) },
                nothingYet = { return HeldStream(chunks, HeldEnd.Open) },
                gone = { return HeldStream(chunks, HeldEnd.Open) },
                reset = { code -> return HeldStream(chunks, HeldEnd.Reset(code)) },
                error = { return HeldStream(chunks, HeldEnd.Open) },
            )
        }
    }
}
