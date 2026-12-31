package app

import com.ditchoom.http.h2.server.Http2Security

suspend fun serve(identity: TlsIdentity) {
    bindHttp2(Http2Security.Tls(TlsServerConfig.of(identity)), at) { }
    bindHttp2(Http2Security.Cleartext, at) { }
    bindHttp2(Http2Security.Tls(TlsServerConfig.of(identity)), at, options) { }
    val text = "Http2Security.Cleartext"
}
