package com.ditchoom.socket.quic.core.edge

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Runs [block] while the setup lane's one worker is blocked, as a blocking setup step (a first native library
 * extraction, a route probe) blocks it: the worker waits on a latch, not a suspension, until [block] returns or [hold]
 * passes. The runtime a connect needs is loaded first, so the hold delays nothing but the lane.
 */
internal suspend fun <T> withLaneHeld(
    hold: Duration = LANE_HOLD,
    block: suspend () -> T,
): T =
    coroutineScope {
        OnSetupLane.run {
            quicheApi
            netStack
        }
        val released = CountDownLatch(1)
        val holding = CompletableDeferred<Unit>()
        launch(setupLane) {
            holding.complete(Unit)
            released.await(hold.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        }
        holding.await()
        try {
            block()
        } finally {
            released.countDown()
        }
    }

/** How long a held lane stays held at most: well past every bound a test of it asserts. */
internal val LANE_HOLD = 8.seconds
