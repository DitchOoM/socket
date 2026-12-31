@file:MustUseReturnValues

package com.ditchoom.transport.tls

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.Value
import com.ditchoom.transport.InternalSocketApi

/** The authorities a certificate has to lead to: a client's for its server ([CertificateCheck.Required.withRoots]). */
sealed interface TrustedRoots {
    /** What this platform trusts. On Android that includes the app's network security configuration, with its own pins. */
    data object System : TrustedRoots

    /** The app's own authorities, and no other; made by [only]. */
    @Value
    class Only internal constructor(
        /** A PEM block each, all in one spelling, so that equal certificates are equal texts. */
        @InternalSocketApi val certificates: List<String>,
    ) : TrustedRoots {
        override fun toString(): String = "Only(${certificates.size} certificates)"
    }

    /** The app's own authorities beside the system's: what either trusts is trusted; made by [systemAnd]. */
    @Value
    class SystemAnd internal constructor(
        /** A PEM block each, all in one spelling, so that equal certificates are equal texts. */
        @InternalSocketApi val certificates: List<String>,
    ) : TrustedRoots {
        override fun toString(): String = "SystemAnd(${certificates.size} certificates)"
    }

    companion object {
        /**
         * Only the authorities in [pem] (`BEGIN CERTIFICATE`, any number), read from its position to its limit and copied, so the buffer may be
         * freed then. Nothing that the system trusts counts beside them, and on Android the app's network security configuration is not asked,
         * nor are its pins.
         */
        fun only(pem: ReadBuffer): Outcome<Only, NotRoots> = authoritiesIn(pem, ::Only)

        /** The authorities in [pem], read as [only] does, beside the system's. This is wider than [System]. */
        fun systemAnd(pem: ReadBuffer): Outcome<SystemAnd, NotRoots> = authoritiesIn(pem, ::SystemAnd)
    }
}

/** Why no [TrustedRoots] could be made of a PEM text: found when they are made, never at a connect. */
@OptIn(ProtocolAuthor::class)
sealed interface NotRoots : Failure {
    override val kind: FailureKind get() = FailureKind.wrongCall

    /** There is no `BEGIN CERTIFICATE` in the text. */
    data object NoCertificate : NotRoots {
        override fun toString(): String = "Failure/NotRoots/NoCertificate"
    }

    /** The certificate at [index] (the first is 0) does not end, or is no certificate. */
    @Value
    class Unreadable(
        val index: Int,
    ) : NotRoots {
        override fun toString(): String = "Failure/NotRoots/Unreadable(index=$index)"
    }

    /**
     * The certificate at [index] (the first is 0) is no authority: its `basicConstraints` do not say `CA:TRUE`. A server's own self-signed
     * certificate goes into [CertificateCheck.PinnedKey].
     */
    @Value
    class NotAnAuthority(
        val index: Int,
    ) : NotRoots {
        override fun toString(): String = "Failure/NotRoots/NotAnAuthority(index=$index)"
    }
}

private inline fun <T : TrustedRoots> authoritiesIn(
    pem: ReadBuffer,
    made: (List<String>) -> T,
): Outcome<T, NotRoots> {
    val text = buildString(pem.remaining()) { for (i in pem.position() until pem.limit()) append((pem[i].toInt() and 0xFF).toChar()) }
    val blocks = text.split(BEGIN).drop(1)
    if (blocks.isEmpty()) return Outcome.failed(NotRoots.NoCertificate)
    val certificates = LinkedHashSet<String>()
    blocks.forEachIndexed { index, block ->
        val body = block.substringBefore(END, missingDelimiterValue = "").filterNot { it.isWhitespace() }
        if (!body.isBase64()) return Outcome.failed(NotRoots.Unreadable(index))
        when (authorityFlagOf(decodedBase64(body))) {
            AuthorityFlag.Unreadable -> return Outcome.failed(NotRoots.Unreadable(index))
            AuthorityFlag.NotAnAuthority -> return Outcome.failed(NotRoots.NotAnAuthority(index))
            AuthorityFlag.Authority -> certificates.add(pemBlock(body)).let { }
        }
    }
    return Outcome.ok(made(certificates.toList()))
}

/** The certificate of [block], one of [TrustedRoots.Only.certificates] or of [TrustedRoots.SystemAnd.certificates]. */
internal fun certificateIn(block: String): ReadBuffer =
    decodedBase64(block.lineSequence().filterNot { it.startsWith("-----") }.joinToString(""))

private fun pemBlock(base64: String): String = base64.chunked(PEM_LINE_CHARS).joinToString("\n", "$BEGIN\n", "\n$END\n")

private const val BEGIN = "-----BEGIN CERTIFICATE-----"
private const val END = "-----END CERTIFICATE-----"
private const val PEM_LINE_CHARS = 64
