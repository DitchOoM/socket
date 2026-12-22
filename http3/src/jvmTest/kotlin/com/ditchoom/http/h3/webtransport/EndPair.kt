package com.ditchoom.http.h3.webtransport

import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.transport.Shutdown
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlin.time.Duration.Companion.seconds

/** Ends both connections of [pair] and runs its virtual clock until both have: a test that is done leaves nothing held. */
internal suspend fun CoroutineScope.endBoth(
    pair: VirtualPair,
    client: QuicConnection,
    server: QuicConnection,
) {
    val closing = async { client.close(Shutdown.Immediate) }
    val closingServer = async { server.close(Shutdown.Immediate) }
    pair.runUntil(within = 30.seconds) { closing.isCompleted && closingServer.isCompleted }
}
