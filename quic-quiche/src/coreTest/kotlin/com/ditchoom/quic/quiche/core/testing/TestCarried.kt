package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.conn.Carried
import com.ditchoom.quic.quiche.core.conn.CarriedCell
import com.ditchoom.quic.quiche.core.loop.Loop
import com.ditchoom.quic.quiche.core.loop.ReceiveRest
import com.ditchoom.quic.quiche.core.path.FeedWake
import com.ditchoom.quic.quiche.core.udp.SocketTicket

/** The network a test client's first socket opened on, and its moves ask for. */
internal val TEST_NETWORK: NetworkId = NetworkId.Link(NetworkKind.Wifi, 1L)

/** Where a test client's loop publishes which socket carries, read by no feed: the first socket, on [TEST_NETWORK]. */
internal fun unreadCarried(): CarriedCell =
    CarriedCell(FeedWake(), Carried(SocketTicket.FIRST, PathKey(family = 4, port = 0, hi = 0L, lo = 0L), TEST_NETWORK))

/** The rest a test client's socket takes when reading it fails, on [loop]'s clock, told to nobody. */
internal fun unwatchedRest(loop: Loop): ReceiveRest = ReceiveRest(loop.port) { _, _ -> }
