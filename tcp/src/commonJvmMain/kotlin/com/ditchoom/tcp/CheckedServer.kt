package com.ditchoom.tcp

import com.ditchoom.address.Host
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.PeerProof
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.TlsVersion
import java.security.cert.X509Certificate
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSession
import kotlin.time.Instant

/**
 * The server of a finished client handshake, its certificate held to what the connect asked of it. [of] is the only way to one, and a client's
 * records take nothing else as the end of the handshake ([TlsRecords.shookHands]).
 *
 * The platform checks the name in the handshake, but how it does so may be the process's to say (Android asks the default `HostnameVerifier` of
 * `HttpsURLConnection`; a security provider may bring a trust manager that checks no name), and a resumed session asks no trust manager at
 * all. So the name is checked here for every handshake, whatever made the engine; [CertificateCheck] alone says when it is not.
 */
internal class CheckedServer private constructor(
    /** What the handshake proved of the server. */
    val proof: PeerProof,
) {
    companion object {
        /**
         * The server of [session], dialled as [host].
         *
         * @throws TransportException when it showed no certificate (RFC 5246 section 7.4.2, RFC 8446 section 4.4.2: a server presents one, and a
         * resumed session keeps the one it was made with), whatever [check] is.
         * @throws java.security.cert.CertificateException when [check] asks for the name and the certificate is not for it, or names the certificate by
         * its key or its hash and it is another ([requireOwnCertificate]).
         */
        fun of(
            session: SSLSession,
            host: Host,
            check: CertificateCheck,
            version: TlsVersion,
            now: Instant,
        ): CheckedServer {
            val chain =
                try {
                    session.peerCertificates
                } catch (e: SSLPeerUnverifiedException) {
                    throw TransportException(TransportFailure.Tls.ServerCertificateRejected(PeerCertificateRejection.NoPeerCertificate), e)
                }
            val certificates = chain.map { it as X509Certificate }
            if (JsseServerName.checksName(check)) requireServerName(certificates, host.certificateHost)
            requireOwnCertificate(check, certificates.first(), now)
            return CheckedServer(PeerProof.atHandshakeEnd(version, check))
        }
    }
}
