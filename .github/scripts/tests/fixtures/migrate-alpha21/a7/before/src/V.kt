package app

import com.ditchoom.quic.trust.PeerCertificateChain
import com.ditchoom.quic.trust.ServerCertVerdict
import com.ditchoom.quic.trust.ServerCertVerifier
import com.ditchoom.quic.trust.PeerCertificate

val v = ServerCertVerifier { chain: PeerCertificateChain -> ServerCertVerdict.Accepted }
val text = "com.ditchoom.quic.trust.ServerCertVerifier"
