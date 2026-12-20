package com.ditchoom.quic.session

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.copyRemainingTo
import com.ditchoom.outcome.Value
import com.ditchoom.quic.InvalidSessionTicketKeyException

/**
 * The key a server encrypts its session tickets under (RFC 8446 §4.6.1). A client's ticket resumes on
 * exactly the servers that hold the key it was encrypted under.
 */
sealed interface QuicSessionTicketKeys {
    /**
     * A key this server generates for itself: its tickets resume on any of its connections until it is
     * closed, and not after. The TLS library rotates it every 48 hours.
     */
    data object PerServer : QuicSessionTicketKeys

    /**
     * One key for every server that holds it, so tickets resume across restarts and across servers.
     * Never rotated for you: anyone holding it can decrypt the tickets issued under it, so rotate it
     * yourself.
     *
     * Build one with `Shared(material)`: the material is exactly [KEY_BYTES] bytes of secret key material, copied
     * without consuming it. Two keys are equal when their material is.
     *
     * @throws InvalidSessionTicketKeyException when the material is any other length.
     */
    @Value
    class Shared private constructor(
        private val key: ReadBuffer,
    ) : QuicSessionTicketKeys {
        /** The key material: a read-only view positioned at its first byte. */
        fun material(): ReadBuffer = key.slice()

        override fun toString(): String = "QuicSessionTicketKeys.Shared"

        companion object {
            /** The length of session ticket key material: a 16-byte name, a 16-byte HMAC key and a 16-byte AES key. */
            const val KEY_BYTES: Int = 48

            /** A key holding a private copy of [material], which is left unconsumed. */
            operator fun invoke(material: ReadBuffer): Shared {
                val length = material.remaining()
                if (length != KEY_BYTES) throw InvalidSessionTicketKeyException(length.bytes)
                return Shared(
                    BufferFactory.managed().allocate(KEY_BYTES.bytes).also {
                        material.copyRemainingTo(it)
                        it.resetForRead()
                    },
                )
            }
        }
    }
}
