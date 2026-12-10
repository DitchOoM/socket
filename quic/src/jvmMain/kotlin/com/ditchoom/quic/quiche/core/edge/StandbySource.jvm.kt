package com.ditchoom.quic.quiche.core.edge

/** A desktop JVM has no standby radio to hold. */
internal actual val standbySourceOfThisRuntime: StandbySource = StandbySource.None
