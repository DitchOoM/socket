package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.EarlyDataRule
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.quiche.HandshakeRecord

/**
 * Which of the two servers one is: what it accepts of a resuming client, and the connection it hands out. The two go together, so the connection of a
 * server that refuses 0-RTT has no call that hands over a stream before its handshake completed.
 */
@OptIn(InternalQuicApi::class)
internal sealed class Serves<C : QuicConnection>(
    private val rule: EarlyDataRule,
) {
    /** [connection], whose handshake settled what [by] says, as this server hands it out. */
    abstract fun connection(
        connection: CoreConnection,
        by: HandshakeRecord.Settled,
    ): C

    /** What runs [connection]'s block and ends it. */
    abstract fun core(connection: C): CoreQuicConnection

    /** [options], with this server's rule whatever they said. */
    fun of(options: QuicServerOptions): QuicServerOptions = options.withEarlyDataRule(rule)

    /** Refuses 0-RTT. */
    data object Confirmed : Serves<CoreQuicConnection>(EarlyDataRule.Refused) {
        override fun connection(
            connection: CoreConnection,
            by: HandshakeRecord.Settled,
        ): CoreQuicConnection = connection.settled(by)

        override fun core(connection: CoreQuicConnection): CoreQuicConnection = connection
    }

    /** Accepts 0-RTT. */
    data object Early : Serves<CoreEarlyQuicConnection>(EarlyDataRule.Accepted) {
        override fun connection(
            connection: CoreConnection,
            by: HandshakeRecord.Settled,
        ): CoreEarlyQuicConnection = connection.settledEarly(by)

        override fun core(connection: CoreEarlyQuicConnection): CoreQuicConnection = connection.core
    }
}
