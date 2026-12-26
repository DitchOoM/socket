@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.http.h3

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/**
 * Whether a field section waits for insertions the peer's encoder has not sent (RFC 9204 §2.1.2). What the peer sent behind such a section can be
 * read by nobody before those come, so when unread bytes leave the peer no room meanwhile that is its own doing: the time does not count as
 * held back by this side. [heldBack] is for how long in all the peer had no room.
 *
 * Any thread asks; the sections come and go on their own coroutines.
 */
internal class InsertsOwed(
    private val heldBack: () -> Duration,
) {
    private sealed interface Sections {
        /** Of the time without room, what was the peer's own before now. */
        val ofThePeers: Duration
    }

    private class None(
        override val ofThePeers: Duration,
    ) : Sections

    /** [count] sections wait, one at the least since the peer had been held back for [from] in all. */
    private class Waiting(
        val count: Int,
        val from: Duration,
        override val ofThePeers: Duration,
    ) : Sections

    private val sections = AtomicReference<Sections>(None(Duration.ZERO))

    /** A section waits from now on. */
    fun one() =
        moves { now ->
            when (now) {
                is None -> Waiting(1, heldBack(), now.ofThePeers)
                is Waiting -> Waiting(now.count + 1, now.from, now.ofThePeers)
            }
        }

    /** One that waited does no more. */
    fun oneLess() =
        moves { now ->
            when (now) {
                is None -> now
                is Waiting ->
                    if (now.count >
                        1
                    ) {
                        Waiting(now.count - 1, now.from, now.ofThePeers)
                    } else {
                        None(now.ofThePeers + sinceItWaits(now))
                    }
            }
        }

    private inline fun moves(next: (Sections) -> Sections) {
        while (true) {
            val now = sections.load()
            if (sections.compareAndSet(now, next(now))) return
        }
    }

    private fun sinceItWaits(sections: Waiting): Duration = (heldBack() - sections.from).coerceAtLeast(Duration.ZERO)

    /** For how long in all this side held the peer back, the time in which the peer owed an insertion left out. */
    fun heldBackByUs(): Duration =
        when (val now = sections.load()) {
            is None -> heldBack() - now.ofThePeers
            is Waiting -> now.from - now.ofThePeers
        }

    /** Whether an insertion is owed now. */
    fun isOwed(): Boolean = sections.load() is Waiting
}
