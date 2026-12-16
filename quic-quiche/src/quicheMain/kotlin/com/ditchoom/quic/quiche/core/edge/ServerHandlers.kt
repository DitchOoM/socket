package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.core.loop.Loop
import com.ditchoom.quic.quiche.core.sched.HandlerChoice
import com.ditchoom.quic.quiche.core.sched.HandlerHome
import com.ditchoom.quic.quiche.core.sched.HandlerPool
import com.ditchoom.quic.quiche.core.sched.HandlerThreads
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.time.MonotonicClock
import kotlin.time.Duration

/** Where a server on [loop] runs its connections' application code: [pool] is the one their handlers are on. */
internal class ServerHandlers(
    choice: HandlerChoice,
    driver: LoopDriver,
    loop: Loop,
    stallBound: Duration,
    clock: LoopClock = MonotonicClock,
) {
    /** The workers' pool, or the loop's for [HandlerChoice.ConnectionLoop]. Its threads, if it has any, are started off the loop when the server's first connection is offered. */
    val pool: HandlerPool =
        when (choice) {
            HandlerChoice.Workers, HandlerChoice.Auto ->
                HandlerPool(
                    threadsOf(driver),
                    SERVER_HANDLER_THREAD,
                    ::poolContained,
                    stallBound,
                    clock,
                )
            HandlerChoice.ConnectionLoop -> loop.handlers.pool(::poolContained)
        }

    val seats =
        HandlerSeats(
            when (choice) {
                HandlerChoice.Auto -> HandlerHome.Auto(pool)
                HandlerChoice.Workers -> HandlerHome.Workers(pool)
                HandlerChoice.ConnectionLoop -> HandlerHome.ConnectionLoop(pool)
            },
            loop.handlers,
        )

    private fun threadsOf(driver: LoopDriver): HandlerThreads =
        when (driver) {
            LoopDriver.OwnThread -> HandlerThreads.Own(HandlerPool.SERVER_THREADS)
            LoopDriver.Caller -> HandlerThreads.ByLoopCaller
        }
}
