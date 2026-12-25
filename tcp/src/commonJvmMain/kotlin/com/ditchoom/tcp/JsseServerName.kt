package com.ditchoom.tcp

import com.ditchoom.address.Host
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.HostnameCheck
import javax.net.ssl.SNIHostName

/**
 * A DNS name as JSSE (and Conscrypt, whose engine takes the same [SNIHostName]) takes one. Its [SNIHostName] holds a name to the host-name
 * rules of RFC 952 (letters, digits and inner hyphens), and its own name check does the same, so a DNS name outside them (`my_service.example`)
 * can be given to neither. Every other TLS library this stack uses takes it.
 *
 * The certificate is checked against the name by JSSE alone: no comparison of ours stands in for the one JSSE cannot make, because a second
 * reading of a name and a certificate is one more place for the two to differ. A connect that has to check the name, and whose name JSSE does
 * not take, ends before it dials ([requireTaken]); one that checks no name is dialled without SNI, as the JDK's own sockets and OkHttp dial it.
 */
internal sealed interface JsseServerName {
    /** JSSE takes the name: it sends [sni] and checks the certificate against the name itself. */
    class Taken(
        val sni: SNIHostName,
    ) : JsseServerName

    /** JSSE refuses the name. */
    data object NotTaken : JsseServerName

    companion object {
        fun of(name: Host.Name): JsseServerName =
            try {
                Taken(SNIHostName(name.ascii))
            } catch (_: IllegalArgumentException) {
                NotTaken
            }

        /** Whether a connect with [check] holds the certificate to the name dialled. */
        fun checksName(check: CertificateCheck): Boolean = check is CertificateCheck.Required && check.hostname == HostnameCheck.Required

        /**
         * Ends a connect to [host] with [check] that JSSE cannot hold to the name, before anything is resolved or dialled.
         *
         * @throws TransportException with [TlsFault.ServerNameNotTaken] when [check] checks the name and [host] is one JSSE does not take.
         */
        fun requireTaken(
            host: Host,
            check: CertificateCheck,
        ) {
            if (host is Host.Name && checksName(check) && of(host) === NotTaken) {
                throw TransportException(TlsFault.ServerNameNotTaken(host.ascii))
            }
        }
    }
}
