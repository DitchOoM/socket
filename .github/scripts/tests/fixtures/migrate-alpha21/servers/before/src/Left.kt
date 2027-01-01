package app

import com.ditchoom.http.h1.H1ServerSettings
import com.ditchoom.http.h3.server.Http3ServerOptions

suspend fun QuicConnection.own() = serveHttp3(options = Http3ServerOptions.Default.withQpackCapacity(4.KiB)) { hello() }
val one = H1ServerSettings.Default.withMaxInFlight(4).withHeadWait(wait)
val two = H2ServerSettings.Default.withProtocol(own)
