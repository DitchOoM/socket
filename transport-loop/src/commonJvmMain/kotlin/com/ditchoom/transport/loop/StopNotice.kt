package com.ditchoom.transport.loop

import java.util.concurrent.atomic.AtomicReference

/** Whether a seat's owner has heard that its loop stopped. */
private enum class Heard { Not, Stopped }

/**
 * How a seat passes on its loop's stop: the owner hears it once, and only then do the seat's waits end
 * [Readiness.Closed], so a waiter that wakes Closed finds its owner already knows why (a datagram channel has already
 * recorded the loop's failure as its close reason, and reports that, not a bare closed channel).
 *
 * The stop can be reported on more than one thread at once: the loop's own stop, and a seat task handed back to a
 * caller that queued it after the stop. A report that loses that race ends nothing itself; the one that won ends every
 * wait once the owner has heard, and a wait that begins in between is still waiting then, so it ends too.
 */
internal class StopNotice<E>(
    private val owner: (E) -> Unit,
    private vararg val sides: ReadinessWait<*>,
) {
    private val heard = AtomicReference(Heard.Not)

    fun stopped(end: E) {
        if (!heard.compareAndSet(Heard.Not, Heard.Stopped)) return
        try {
            owner(end)
        } finally {
            for (side in sides) side.shut()
        }
    }
}
