package com.ditchoom.transport.tls

import com.ditchoom.outcome.Value

/** Whether the server certificate's name must cover the host the client connected to. */
enum class HostnameCheck {
    /** The certificate must name the host (SAN, or the common name where no SAN is present). */
    Required,

    /** Any name is accepted; the certificate chain is still checked. */
    Skipped,
}

/** How a TLS client checks the server's certificate. */
sealed interface CertificateCheck {
    /** The chain must lead to a trusted root and be within its validity period; [hostname] says whether the name is checked too. */
    @Value
    class Required(
        val hostname: HostnameCheck = HostnameCheck.Required,
    ) : CertificateCheck

    /** Any certificate is accepted, whatever its chain, validity or name. For development and testing only. */
    data object Skipped : CertificateCheck
}
