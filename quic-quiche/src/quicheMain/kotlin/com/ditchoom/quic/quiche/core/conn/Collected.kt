package com.ditchoom.quic.quiche.core.conn

/**
 * What a serve left: everything collected, a batch that filled with more waiting, a caller that had to leave, or the
 * connection's CONNECTION_CLOSE in the batch: whoever is inside hands that batch to the socket, then serves the
 * connection again, which ends it.
 *
 * Two while datagrams wait for room on the carrying socket ([com.ditchoom.quic.quiche.core.udp.CarryingRoom]): only what leaves from others was
 * collected, and room for the rest brings the next serve ([HeldBack]); or those that wait are not to be sent any more
 * ([overtaken]), nothing was collected, and the loop drops them and serves again ([Overtaken]).
 */
internal enum class Collected { Everything, MoreWaiting, Abandoned, CloseOut, HeldBack, Overtaken }
