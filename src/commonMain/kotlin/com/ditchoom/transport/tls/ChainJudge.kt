package com.ditchoom.transport.tls

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.transport.ChainFault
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

/** Whose chain a judge is asked about: a server's, which names itself, or a client's, which is held to being one that may show itself to a server. */
@InternalSocketApi
enum class ChainRole { Server, Client }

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

/**
 * Asks [first], and [second] about a chain that [first] does not trust: each on its own, so a certificate that one of them trusts is no link of a
 * path that ends in the other. When both refuse, the answer is the one that says more than that the root is not known, else the second's.
 */
@InternalSocketApi
fun eitherTrusts(
    first: ChainJudge,
    second: ChainJudge,
): ChainJudge =
    ChainJudge { serverName, chain ->
        when (val said = first.judge(serverName, chain)) {
            is SystemTrustVerdict.Trusted -> said
            is SystemTrustVerdict.Untrusted, is SystemTrustVerdict.Refused ->
                when (val other = second.judge(serverName, chain)) {
                    is SystemTrustVerdict.Trusted -> other
                    is SystemTrustVerdict.Untrusted, is SystemTrustVerdict.Refused -> if (said.knewTheRoot()) said else other
                }
        }
    }

private fun SystemTrustVerdict.knewTheRoot(): Boolean =
    when (this) {
        is SystemTrustVerdict.Refused ->
            when (val why = rejection) {
                is PeerCertificateRejection.ChainNotVerified -> why.verdict.fault != ChainFault.UntrustedIssuer
                else -> false
            }
        is SystemTrustVerdict.Trusted, is SystemTrustVerdict.Untrusted -> false
    }
