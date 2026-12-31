package com.ditchoom.tcp

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.unwrapFully

/**
 * Where a read's ciphertext goes, asked for only when the bytes have arrived: a connection waiting for its peer holds no
 * buffer. A read calls [room] once, after it knows bytes are there, and reads into what it returns.
 */
internal interface CiphertextRoom {
    /** A buffer in write mode, holding the ciphertext kept from before; the read adds what arrived. */
    fun room(): BaseJvmBuffer
}

/**
 * The handshake's ciphertext buffer: taken from [source] when a read has bytes for it ([room]), given back when every
 * byte in it was opened or the handshake ends.
 */
internal class HandshakeInbound(
    private val source: ReadBufferSource,
    private val size: Int,
    /** Hears that bytes came as their room is asked for, before the handshake has its next turn. */
    private val arrival: Arrival,
) : CiphertextRoom {
    private sealed interface Held {
        data object Nothing : Held

        class Lease(
            val bytes: PlatformBuffer,
        ) : Held
    }

    private var held: Held = Held.Nothing

    /** The buffer; an empty one while no read has asked for room (a read that gave no bytes). */
    fun buffer(): BaseJvmBuffer =
        when (val held = held) {
            is Held.Lease -> held.bytes.unwrapFully() as BaseJvmBuffer
            Held.Nothing -> emptyPlainText()
        }

    fun hasRemaining(): Boolean = buffer().hasRemaining()

    /** In read mode after the read that filled it, whether or not that read failed. */
    fun readable() {
        if (held is Held.Lease) buffer().resetForRead()
    }

    override fun room(): BaseJvmBuffer {
        arrival.heard()
        // After a partial record the buffer is the one already holding it, compacted into write mode.
        if (held === Held.Nothing) {
            held = Held.Lease(source.takeRaw(size.bytes))
            buffer().resetForWrite()
        }
        return buffer()
    }

    fun release() {
        when (val gone = held) {
            is Held.Lease -> {
                held = Held.Nothing
                source.giveBackRaw(gone.bytes)
            }
            Held.Nothing -> Unit
        }
    }
}
