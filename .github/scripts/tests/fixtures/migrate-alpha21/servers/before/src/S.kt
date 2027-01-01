package app

import com.ditchoom.http.h2.H2ServerSettings
import com.ditchoom.http.h2.server.Http2ServerOptions
import com.ditchoom.http.h3.server.Http3ServerOptions

val two = Http2ServerOptions.Default.withSettings(H2ServerSettings.Default.withMaxConcurrentStreams(1_000)).withIdleWait(Deadline.Within(5.seconds)).withDispatcher(pump)
val three = Http3ServerOptions.Default.withHeadWait(wait(3)).withUdpProxy(use)
val plain = Http3ServerOptions.Default

suspend fun servers() {
    bindHttp3(engine, at, tls, Http3ServerOptions.Default.withQpackCapacity(4.KiB)) { serve { hello() } }
    bindHttp2(at, tls, Http2ServerOptions.Default) { serve { hello() } }
}

val text = "Http2ServerOptions.Default"
