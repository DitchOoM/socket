package com.ditchoom.quic.quiche.core.edge

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Runs [block] while the setup lane's one worker is blocked, as a blocking setup step (a first native library
 * extraction, a route probe) blocks it: the worker waits on a latch, not a suspension, until [block] returns (or, at the
 * outside, [hold] passes). The runtime a connect needs is loaded first, so the hold delays nothing but the lane.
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

/**
 * How long a held lane stays held at most: far past every hang guard of a test of it. A test is let go of the lane when its block
 * returns, so a connect that ended while the lane was held ended by its own bound; one that waited for the lane is a hang the
 * guard fails by name. Nothing reads how long either took.
 */
internal val LANE_HOLD = 60.seconds
