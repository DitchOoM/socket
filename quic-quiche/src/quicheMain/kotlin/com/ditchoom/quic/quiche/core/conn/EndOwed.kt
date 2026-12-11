package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.Holding
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.life.endOf

/**
 * Runs [end] with the end a connection owes once its CONNECTION_CLOSE left quiche in the batch its last serve collected:
 * past its close point with the close out of quiche ([Holding.Ids]: kept to answer late packets, or silent) is the state
 * only that serve leaves, so whoever is inside next, after the batch was handed to the socket, ends it as its close said.
 */
internal inline fun ConnParts.endOwed(end: (ConnEnd) -> Unit) {
    val closing =
        when (val now = life.view()) {
            is Life.Closing -> now
            is Life.Running, is Life.Over -> return
        }
    when (life.linger.holds()) {
        Holding.Ids -> end(endOf(closing))
        Holding.Quiche, Holding.Nothing -> Unit
    }
}
