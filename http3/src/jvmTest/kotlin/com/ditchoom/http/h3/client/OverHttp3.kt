package com.ditchoom.http.h3.client

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicConnection
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * The client role over a connection a test built (a virtual pair's end), through the library's own bootstrap, and [block] with it:
 * what `connectHttp3` does once the QUIC connection is made. When [block] ends the requests it left in flight are cut and the
 * connection closes, gracefully after a return and at once after a throw.
 */
internal suspend fun <R> QuicConnection.overHttp3(
    config: TransportConfig = TransportConfig.Default,
    maxPushId: Long = -1,
    webTransport: WebTransportUse = WebTransportUse.Off,
    block: suspend Http3Connection.() -> R,
): R {
    val connection =
        bootstrapped(this, config, maxPushId, webTransport, Dialed.Target(Dial("localhost", 443))).getOrElse {
            error("no HTTP/3 connection over $this: $it")
        }
    var returned = false
    try {
        return connection.block().also { returned = true }
    } finally {
        withContext(NonCancellable) {
            connection.cutRequestsInFlight()
            connection.close(
                if (returned) {
                    com.ditchoom.transport.Shutdown
                        .Graceful()
                } else {
                    com.ditchoom.transport.Shutdown.Immediate
                },
            )
        }
    }
}
