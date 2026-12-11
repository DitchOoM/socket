package com.ditchoom.quic.quiche

import com.ditchoom.network.NetworkKind
import com.ditchoom.quic.PinnedRadioRefusal
import com.ditchoom.quic.notPinnable
import kotlinx.coroutines.Job
import kotlin.time.Duration

/** A desktop JVM cannot bind a socket to one radio. */
internal actual val platformPinnableRadios: Set<NetworkKind.Radio> = emptySet()

internal actual suspend fun pinnedRadioOpener(
    radio: NetworkKind.Radio,
    bound: Duration,
    lifetime: Job,
): ConnectedUdpOpener = throw notPinnable(radio, PinnedRadioRefusal.EngineCannotPin)
