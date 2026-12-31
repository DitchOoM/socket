package app

import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ClientTrust

fun check(): Any = QuicCertificateCheck.Required.Default.withRoots(ClientTrust.System)
val own = ClientTrust.Anchors(pem)
val text = "QuicCertificateCheck.Skipped"
// QuicCertificateCheck.Skipped
val other = MyQuicCertificateCheck.Skipped
