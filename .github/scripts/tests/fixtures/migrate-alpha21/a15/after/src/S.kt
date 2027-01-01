package app

import com.ditchoom.http.h2.server.Http2Security
import com.ditchoom.http.h2.server.bindHttp2
import com.ditchoom.tcp.ServerTls

suspend fun serve(identity: TlsIdentity, at: BindTo) {
    bindHttp2(at, TlsServerConfig.of(identity)) { serve { routes.answer(this) } }
    owner.bindHttp2(at, ServerTls.Plaintext) { serve {
        respond(Status.NoContent)
    } }
    bindHttp2(Http2Security.Tls(tls), at, options) { respond(Status.NoContent) }
    bindHttp3(Quiche, at, QuicTlsConfig.of(identity)) { serve { respond(Status.NoContent) } }
    bindHttp3(Quiche, at, QuicTlsConfig.of(identity)) { serve { respond(Status.NoContent) } }
    bindHttp2(at, tls) { println(port) }
    val text = "bindHttp2(Http2Security.Cleartext, at) { }"
}
