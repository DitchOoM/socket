package app

import com.ditchoom.quic.trust.LeafPins
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.tls.ClientTrust

fun check(): Any = QuicCertificateCheck.Required.Default.withRoots(ClientTrust.System)
val own = ClientTrust.Anchors(pem)
val text = "QuicCertificateCheck.Skipped"
// QuicCertificateCheck.Skipped
val other = MyQuicCertificateCheck.Skipped
val pinned = QuicCertificateCheck.PinnedOnly.of(LeafPins.AnyOf.of(first, second)).withVerifiers(mine)

fun hash(why: Any) = why is TrustFailure.Pin
