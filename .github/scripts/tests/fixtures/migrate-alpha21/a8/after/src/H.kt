package app

import com.ditchoom.http.h2.server.Http2Security
import com.ditchoom.tcp.ServerTls

suspend fun serve(identity: TlsIdentity) {
    bindHttp2(TlsServerConfig.of(identity), at) { }
    bindHttp2(ServerTls.Plaintext, at) { }
    bindHttp2(TlsServerConfig.of(identity), at, options) { }
    val text = "Http2Security.Cleartext"
}
