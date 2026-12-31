@file:OptIn(InternalQuicApi::class, InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.Arrival
import com.ditchoom.outcome.End
import com.ditchoom.quic.BesideTheVpn
import com.ditchoom.quic.EarlyQuicConnection
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.ObservableQuicLink
import com.ditchoom.quic.PeerRoom
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Tallied

/** The connection of a server that accepts 0-RTT ([Serves.Early]): [core], and the two calls that hand a stream over as it arrives. */
internal class CoreEarlyQuicConnection(
    val core: CoreQuicConnection,
) : EarlyQuicConnection,
    QuicConnection by core,
    ObservableQuicLink by core,
    PeerRoom by core,
    BesideTheVpn by core,
    Tallied by core {
    override suspend fun acceptEachEarly(each: suspend (Arrival<QuicStream>) -> Unit): End = core.eachBidirectional(each)

    override suspend fun acceptUniEachEarly(each: suspend (Arrival<QuicReceiveStream>) -> Unit): End = core.eachReceiveOnly(each)
}
