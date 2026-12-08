package com.ditchoom.socket.quic.core.conn

/**
 * What a serve left: everything collected, a batch that filled with more waiting, a caller that had to leave, or the
 * connection's CONNECTION_CLOSE in the batch: whoever is inside hands that batch to the socket, then serves the
 * connection again, which ends it.
 */
internal enum class Collected { Everything, MoreWaiting, Abandoned, CloseOut }
