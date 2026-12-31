package app

import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.tls.ClientTrust
import com.ditchoom.transport.tls.TrustedRoots

fun check(): Any = CertificateCheck.Required.Default.withRoots(TrustedRoots.System)
val own = ClientTrust.Anchors(pem)
val text = "QuicCertificateCheck.Skipped"
// QuicCertificateCheck.Skipped
val other = MyQuicCertificateCheck.Skipped
val pinned = CertificateCheck.ShortLivedCertificate.of(first, second).withVerifiers(mine)

fun hash(why: Any) = why is TrustFailure.Hash
