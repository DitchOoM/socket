@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.testkit.app

import com.ditchoom.outcome.LossKind
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.testkit.net.NetSocket

/**
 * Ends [connection], a connection the app's peer accepted, as a lost network does: both ends read and send `Lost(`[why]`)`, after the
 * bytes the peer wrote before have arrived (so the app reads what was sent, then the loss). A connection that is not the network's own
 * is left alone.
 */
fun AppReplay.loseAfterDelivery(
    connection: TcpConnection,
    why: LossKind,
) {
    if (connection is NetSocket) connection.loseAfterDelivery(why)
}

/** Ends [connection] with a reset of the path, after the bytes the peer wrote before have arrived. */
fun AppReplay.resetAfterDelivery(connection: TcpConnection) {
    if (connection is NetSocket) connection.resetAfterDelivery()
}
