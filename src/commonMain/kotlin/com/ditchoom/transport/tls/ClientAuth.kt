package com.ditchoom.transport.tls

import com.ditchoom.buffer.ReadBuffer

/** Whether a TLS server asks its clients for a certificate. */
sealed interface ClientAuth {
    /** No certificate is requested. */
    data object None : ClientAuth

    /** A certificate is requested; a client that sends none is served, a client whose chain [trust] refuses is not. */
    data class Optional(
        val trust: ClientTrust,
    ) : ClientAuth

    /** A certificate is required: a client that sends none, or whose chain [trust] refuses, is refused. */
    data class Required(
        val trust: ClientTrust,
    ) : ClientAuth
}
