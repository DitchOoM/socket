package com.ditchoom.transport

import java.security.cert.CertificateException
import java.security.cert.X509Certificate

/**
 * Holds [certificate], a server's own, to [serverName] (a `Host.certificateHost`, taken as it is), by the rule of every platform whose TLS leaves
 * it to us ([serverNameVerdict]). The one check of a server's name on the JVM and Android, for TLS over TCP and for QUIC: it asks nothing that is
 * set for the process, such as `HttpsURLConnection`'s hostname verifier.
 *
 * @throws CertificateException when the certificate is not for that name; [chainVerdictOf] reads it as [ChainFault.NameMismatch], with both
 * names in its text.
 */
@InternalSocketApi
fun requireCertificateNames(
    certificate: X509Certificate,
    serverName: String,
) = when (val verdict = serverNameVerdict(certifiedNames(certificate.subjectAlternativeNames.orEmpty()), serverName)) {
    ServerNameVerdict.Covered -> Unit
    is ServerNameVerdict.NotCovered -> throw NotForServer(verdict.said)
}

/** A certificate that is not for the server dialled. */
internal class NotForServer(
    said: String,
) : CertificateException(said)

/** The server names among [names], as `X509Certificate.getSubjectAlternativeNames` lists them: a GeneralName's choice and its value. */
internal fun certifiedNames(names: Collection<List<*>>): List<CertifiedName> =
    names.mapNotNull {
        when {
            it.size < 2 -> null
            it[0] == DNS_NAME -> CertifiedName.Dns(it[1].toString())
            it[0] == ADDRESS -> CertifiedName.Address(it[1].toString())
            else -> null
        }
    }

/** GeneralName's choices (RFC 5280 section 4.2.1.6). */
private const val DNS_NAME = 2
private const val ADDRESS = 7
