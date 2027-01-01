package app

import com.ditchoom.http.h2.H2ServerSettings
import com.ditchoom.http.h3.server.H3ServerSettings
import com.ditchoom.http.h3.server.withHttp3
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.server.ServerWaits
import com.ditchoom.http.serving.withDispatcher
import com.ditchoom.http.serving.withHttp2

val two = HttpServerOptions.Default.withWaits(ServerWaits.Default.withIdle(Deadline.Within(5.seconds))).withHttp2(H2ServerSettings.Default.withMaxConcurrentStreams(1_000)).withDispatcher(pump)
val three = HttpServerOptions.Default.withWaits(ServerWaits.Default.withHead(wait(3))).withHttp3(H3ServerSettings.Default.withUdpProxy(use))
val plain = HttpServerOptions.Default

suspend fun servers() {
    bindHttp3(engine, at, tls, HttpServerOptions.Default.withHttp3(H3ServerSettings.Default.withQpackCapacity(4.KiB))) { serve { hello() } }
    bindHttp2(at, tls, HttpServerOptions.Default) { serve { hello() } }
}

val text = "Http2ServerOptions.Default"
