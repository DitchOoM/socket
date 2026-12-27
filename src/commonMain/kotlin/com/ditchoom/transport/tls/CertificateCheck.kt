package com.ditchoom.transport.tls

import com.ditchoom.outcome.Value

/** Whether the server certificate's name must cover the host the client connected to. */
enum class HostnameCheck {
    /**
     * One of the certificate's subject alternative names must be the host (RFC 9525): an address as an address, a name as itself or one label
     * under a `*.`. A common name is not looked at, except by native Linux for a certificate without subject alternative names.
     */
    Required,

    /** Any name is accepted; the certificate chain is still checked. TCP only: QUIC always checks the name, and refuses a connect that asks for this. */
    Skipped,
}

/** How a client checks the server's certificate, over TCP (`TlsConfig`) and QUIC (`QuicOptions`) alike. */
sealed interface CertificateCheck {
    /** The chain must lead to a trusted root and be within its validity period; [hostname] says whether the name is checked too. */
    @Value
    class Required(
        val hostname: HostnameCheck = HostnameCheck.Required,
    ) : CertificateCheck

    /** Any certificate is accepted, whatever its chain, validity or name. For development and testing only. */
    data object Skipped : CertificateCheck
}
