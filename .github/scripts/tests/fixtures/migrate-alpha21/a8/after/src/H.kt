package app

import com.ditchoom.http.h2.server.Http2Security
import com.ditchoom.tcp.ServerTls

suspend fun serve(identity: TlsIdentity) {
    // the whole call is A15's: half of it is nobody's
    bindHttp2(Http2Security.Tls(TlsServerConfig.of(identity)), at) { }
    bindHttp2(Http2Security.Cleartext, at) { }
    val security = TlsServerConfig.of(identity)
    val open = ServerTls.Plaintext
    val text = "Http2Security.Cleartext"
}
