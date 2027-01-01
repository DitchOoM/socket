package app

import com.ditchoom.http.h2.server.Http2Security
import com.ditchoom.http.h2.server.bindHttp2

suspend fun serve(identity: TlsIdentity, at: BindTo) {
    bindHttp2(Http2Security.Tls(TlsServerConfig.of(identity)), at) { routes.answer(this) }
    owner.bindHttp2(Http2Security.Cleartext, at) {
        respond(Status.NoContent)
    }
    bindHttp2(Http2Security.Tls(tls), at, options) { respond(Status.NoContent) }
    bindHttp3(Quiche, QuicTlsConfig.of(identity), at) { respond(Status.NoContent) }
    bindHttp3(Quiche, at, QuicTlsConfig.of(identity)) { serve { respond(Status.NoContent) } }
    bindHttp2(at, tls) { println(port) }
    val text = "bindHttp2(Http2Security.Cleartext, at) { }"
}
