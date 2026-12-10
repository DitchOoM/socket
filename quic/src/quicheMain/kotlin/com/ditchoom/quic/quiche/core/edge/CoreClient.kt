package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.core.conn.Conn
import com.ditchoom.quic.quiche.core.loop.Loop
import com.ditchoom.quic.quiche.core.udp.SocketReport
import com.ditchoom.quic.quiche.core.udp.listForFailures

/** A connected [connection] with the [conn] and the shared [loop] under it, for what measures them. */
internal class CoreClient(
    val connection: CoreConnection,
    val conn: Conn,
    val loop: Loop,
    /** The socket's granted buffer sizes, and its drop count on demand. */
    val socket: SocketReport,
    /** The connection's parts on its loop, which a move is asked of. */
    val parts: ClientParts,
) {
    init {
        listForFailures(socket, QuicRole.Client)
    }
}
