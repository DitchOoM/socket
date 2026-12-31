@file:MustUseReturnValues

package com.ditchoom.quic

import com.ditchoom.io.Arrival
import com.ditchoom.outcome.End
import com.ditchoom.transport.InternalSocketApi

/**
 * A server's opt-in to 0-RTT (RFC 9001 section 4.6.1), passed to `bindQuic`: [Accepted] is its only value, and leaving the argument out is the
 * refusal. It changes the listener's type, so code that never asked for 0-RTT cannot be handed bytes that may be a replay.
 */
sealed interface EarlyData {
    /**
     * 0-RTT is accepted from clients that resume a session, and the session tickets the server issues permit it. 0-RTT data can be replayed
     * (RFC 8446 section 8): somebody who recorded a client's first datagrams can send them again. So a stream the client opened in them is handed
     * over as [Arrival.Early] by [EarlyQuicConnection.acceptEachEarly], and by every other accept only once the handshake completed, which a replay
     * never does. A datagram the client sent as 0-RTT reaches no receive before that either.
     *
     * The handler itself starts once 0-RTT is accepted, so work it does before it reads can run for a replayed handshake too. It starts with the
     * client's certificate that the resumed session carries, the one [QuicTlsConfig.clientAuth] had checked when the session's ticket was issued.
     *
     * A client asks for 0-RTT per connection through [QuicClientOptions.resumption].
     */
    data object Accepted : EarlyData
}

/**
 * A connection of a server that was bound with [EarlyData.Accepted]: a [QuicConnection] that can also hand over a stream its client opened in
 * 0-RTT data before the handshake completed, when its bytes may still be a replay. [acceptEach] and [acceptUniEach] never do: they hold such a
 * stream until the handshake completed.
 */
@SubclassOptInRequired(InternalSocketApi::class)
interface EarlyQuicConnection : QuicConnection {
    /**
     * [acceptEach], at once: a stream that arrived in 0-RTT data is handed over as [Arrival.Early], a handle with no read verbs until the app
     * waits for the handshake ([Arrival.Early.confirmed]) or vouches for a replay ([Arrival.Early.acceptReplay]); every other one as
     * [Arrival.Confirmed]. It and [acceptEach] take the same streams, so a connection runs one of the two.
     */
    suspend fun acceptEachEarly(each: suspend (Arrival<QuicStream>) -> Unit): End

    /** As [acceptEachEarly], for the receive-only streams the peer opens. */
    suspend fun acceptUniEachEarly(each: suspend (Arrival<QuicReceiveStream>) -> Unit): End
}
