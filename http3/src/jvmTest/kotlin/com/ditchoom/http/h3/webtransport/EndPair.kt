package com.ditchoom.http.h3.webtransport

import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlin.time.Duration.Companion.seconds

/** Ends both connections of [pair] and runs its virtual clock until both have: a test that is done leaves nothing held. */
internal suspend fun CoroutineScope.endBoth(
    pair: VirtualPair,
    client: QuicConnection,
    server: QuicConnection,
) {
    val closing = async { client.abort(QuicAppErrorCode(0)) }
    val closingServer = async { server.abort(QuicAppErrorCode(0)) }
    pair.runUntil(within = 30.seconds) { closing.isCompleted && closingServer.isCompleted }
}
