package com.ditchoom.socket.quic.core.edge

/** Kotlin/Native holds no standby link: no native socket is pinned to a network yet. */
internal actual val standbySourceOfThisRuntime: StandbySource = StandbySource.None
