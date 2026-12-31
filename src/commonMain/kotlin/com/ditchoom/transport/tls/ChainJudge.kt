package com.ditchoom.transport.tls

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.SystemTrustFailure

/**
 * A trust store that judges a whole chain (DER, the server's own certificate first) for a server's name. It suspends rather than blocks its
 * caller's thread: a connect bounds it with what is left of its handshake's budget, and a blocked thread cannot be interrupted.
 */
@InternalSocketApi
fun interface ChainJudge {
    suspend fun judge(
        serverName: String,
        chain: List<ReadBuffer>,
    ): SystemTrustVerdict
}

/** A platform trust store's answer for one chain. */
@InternalSocketApi
sealed interface SystemTrustVerdict {
    /**
     * The chain is trusted. [path] says which certificates were checked for that, DER, from the server's own to the root: some that the server
     * sent may not be among them. A platform that does not keep the path works it out when asked, which may block.
     */
    class Trusted(
        val path: () -> List<ReadBuffer>,
    ) : SystemTrustVerdict {
        override fun toString(): String = "Trusted"
    }

    class Untrusted(
        val failure: SystemTrustFailure,
    ) : SystemTrustVerdict {
        override fun toString(): String = "Untrusted($failure)"
    }

    /** Refused with a [rejection] of the platform's own making, the one its TLS would have given. */
    class Refused(
        val rejection: PeerCertificateRejection,
    ) : SystemTrustVerdict {
        override fun toString(): String = "Refused($rejection)"
    }
}
