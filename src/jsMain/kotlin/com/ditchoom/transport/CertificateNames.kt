package com.ditchoom.transport

/**
 * Holds a server's certificate to [serverName] (a `Host.certificateHost`, taken as it is), by the rule of every platform whose TLS leaves it to us
 * ([serverNameVerdict]). [subjectAltName] is Node's text of the certificate's subject alternative names (`getPeerCertificate().subjectaltname`),
 * empty for one without. It asks nothing that is set for the process, such as `tls.checkServerIdentity`.
 *
 * @throws TransportException when the certificate is not for that name: [ChainFault.NameMismatch], with both names in its text.
 */
@InternalSocketApi
fun requireCertificateNames(
    subjectAltName: String,
    serverName: String,
) = when (val verdict = serverNameVerdict(certifiedNames(subjectAltName), serverName)) {
    ServerNameVerdict.Covered -> Unit
    is ServerNameVerdict.NotCovered ->
        throw TransportException(
            TransportFailure.Tls.ServerCertificateRejected(
                PeerCertificateRejection.ChainNotVerified(
                    serverName,
                    ChainVerdict(ChainFault.NameMismatch, PlatformVerifyError.X509(X509_V_ERR_HOSTNAME_MISMATCH, verdict.said)),
                    TrustStoreUsed.NotReported,
                    PresentedChain.NotReported,
                ),
            ),
        )
}

/**
 * The server names in Node's [subjectAltName]: `DNS:a.example, IP Address:192.0.2.1, URI:...`. A name with a character that could be taken for
 * the list's own (a comma, a quote, a control character) is a JSON string in it: `DNS:"a.example, DNS:b.example"` is one name. A text that
 * breaks that rule says nothing certain of any name, and has none.
 */
internal fun certifiedNames(subjectAltName: String): List<CertifiedName> {
    val names = ArrayList<CertifiedName>()
    var at = 0
    while (at < subjectAltName.length) {
        val colon = subjectAltName.indexOf(':', at)
        if (colon < 0) return emptyList()
        val kind = subjectAltName.substring(at, colon)
        at = colon + 1
        val value: String
        if (at < subjectAltName.length && subjectAltName[at] == '"') {
            val quoted = quotedName.matchAt(subjectAltName, at)?.value ?: return emptyList()
            value = JSON.parse(quoted)
            at += quoted.length
        } else {
            val end = subjectAltName.indexOf(',', at).let { if (it < 0) subjectAltName.length else it }
            value = subjectAltName.substring(at, end)
            if ('"' in value) return emptyList()
            at = end
        }
        when (kind) {
            "DNS" -> names += CertifiedName.Dns(value)
            "IP Address" -> names += CertifiedName.Address(value)
        }
        if (at == subjectAltName.length) break
        if (!subjectAltName.startsWith(SEPARATOR, at)) return emptyList()
        at += SEPARATOR.length
    }
    return names
}

/** A JSON string (RFC 8259 section 7). */
private val quotedName = Regex("\"(?:[^\"\\\\\\u0000-\\u001f]|\\\\(?:[\"\\\\/bfnrt]|u[0-9a-fA-F]{4}))*\"")

private const val SEPARATOR = ", "

/** openssl/x509_vfy.h. */
private const val X509_V_ERR_HOSTNAME_MISMATCH = 62
