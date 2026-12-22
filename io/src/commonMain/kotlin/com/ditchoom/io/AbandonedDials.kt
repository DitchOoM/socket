package com.ditchoom.io

import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Redial
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlin.concurrent.atomics.AtomicBoolean

/**
 * What [dial] answers, or [abandoned] when the session is closed first ([Driven.whenAbandoned]): then [dial] is cancelled, gives back
 * what it holds as it does for any cancellation, and has ended when this returns. A dial that was done just before is answered as it
 * is, so nothing it opened is lost: its link is aborted on its first turn. The same holds when the one who runs the session was
 * cancelled as the dial ended: what it opened is answered, and the pump it is handed to closes it at its first wait.
 */
@InternalIoApi
@ExperimentalSansIoApi
suspend fun <T : Any> Driven.dialUnlessAbandoned(
    abandoned: T,
    dial: suspend () -> T,
): T {
    val gaveUp = AtomicBoolean(false)
    val done = ArrayList<T>(1)
    try {
        coroutineScope {
            val dialling = this
            whenAbandoned {
                gaveUp.store(true)
                dialling.cancel()
            }
            ensureActive()
            done += dial()
        }
    } catch (e: CancellationException) {
        // A dial that ended is answered whoever was cancelled meanwhile: only the caller can end what it opened.
        if (done.isNotEmpty()) return done[0]
        if (!gaveUp.load()) throw e
        // The one who runs the session may have been cancelled as well: that is not ours to answer.
        currentCoroutineContext().ensureActive()
    }
    return done.firstOrNull() ?: abandoned
}

/** Returns at [until] on this clock, or at once when [redial] rang before or rings while sleeping (a hint, or the session closing). */
@InternalIoApi
@ExperimentalSansIoApi
suspend fun Clock.sleepUntilOrRung(
    until: Nanos,
    redial: Redial,
) {
    val rang = Channel<Unit>(Channel.CONFLATED)
    if (!redial.arm(LaneWake { rang.trySend(Unit) })) return
    try {
        coroutineScope {
            val sleeper = launch { sleepUntil(until) }
            select<Unit> {
                sleeper.onJoin { }
                rang.onReceive { }
            }
            sleeper.cancel()
        }
    } finally {
        redial.disarm()
    }
}
