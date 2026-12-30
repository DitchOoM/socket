package com.ditchoom.quic

import com.ditchoom.outcome.Value
import com.ditchoom.transport.tls.TlsIdentity

/** The identity a connect borrows from [QuicClientOptions.withClientIdentity]. Never read key material for equality or logging. */
@InternalQuicApi
sealed interface QuicClientIdentity {
    data object None : QuicClientIdentity

    @Value
    class Presents(
        val identity: TlsIdentity,
    ) : QuicClientIdentity {
        override fun equals(other: Any?): Boolean = other is Presents && identity === other.identity

        override fun hashCode(): Int = 1

        override fun toString(): String = "Presents(redacted)"
    }
}
