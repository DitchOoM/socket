package com.ditchoom.socket.quic.core.edge

/**
 * Kotlin/Native holds no standby link. Apple can pin a move's second connection to the cellular interface, but nothing keeps
 * that link attached, so [com.ditchoom.socket.quic.StandbyLink.KeepCellularReady] is refused.
 */
internal actual val standbySourceOfThisRuntime: StandbySource = StandbySource.None
