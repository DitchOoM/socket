package app

import com.ditchoom.transport.tls.PeerCertificateChain
import com.ditchoom.transport.tls.ServerCertVerdict
import com.ditchoom.transport.tls.ServerCertVerifier
import com.ditchoom.quic.trust.PeerCertificate

val v = ServerCertVerifier { chain: PeerCertificateChain -> ServerCertVerdict.Accepted }
val text = "com.ditchoom.quic.trust.ServerCertVerifier"
