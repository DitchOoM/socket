package com.ditchoom.socket.quic.core.conn

import com.ditchoom.socket.quic.core.life.QuicheConnRef
import com.ditchoom.socket.quic.core.observe.Confined

/** Whether a datagram just written is of a client's 0-RTT flight. */
internal enum class Leaving { Yes, No }

/** Who says whether a connection is sending early data: nobody (a server), or quiche (a client). */
internal sealed interface EarlySource {
    data object None : EarlySource

    class Quiche(
        val q: QuicheConnRef,
    ) : EarlySource
}

/**
 * Whether a connection's 0-RTT flight is leaving, which its pacer lets go unpaced: what a client's 0-RTT block wrote
 * leaves as fast as the congestion window lets, so it travels as 0-RTT and is not paced past the handshake's completion
 * into 1-RTT. Pacing is a SHOULD (RFC 9002 section 7.7), and the congestion window still bounds the burst; a server's
 * datagrams are always paced. quiche says while it is sending early data; once it says not, the flight is over and
 * quiche is not asked again. Inside the connection only.
 */
@Confined
internal class EarlyFlight(
    private val source: EarlySource,
) {
    private var flight =
        when (source) {
            is EarlySource.None -> Leaving.No
            is EarlySource.Quiche -> Leaving.Yes
        }

    fun leaving(): Leaving {
        if (flight == Leaving.No) return Leaving.No
        when (source) {
            is EarlySource.None -> Unit
            is EarlySource.Quiche -> if (!source.q.api.connIsInEarlyData(source.q.handle)) flight = Leaving.No
        }
        return flight
    }
}
