package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.QuicRole
import com.ditchoom.socket.quic.core.conn.Conn
import com.ditchoom.socket.quic.core.loop.Loop
import com.ditchoom.socket.quic.core.udp.SocketReport
import com.ditchoom.socket.quic.core.udp.listForFailures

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
