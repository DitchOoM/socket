package com.ditchoom.io.chunk

import com.ditchoom.io.InternalIoApi
import kotlinx.coroutines.yield
import kotlin.concurrent.Volatile

/**
 * How many calls in a row were made with no turn for the other coroutines of the caller's thread. A call that is answered at once never
 * suspends, so a caller that always finds data, or room, would keep its thread from them. At each [LONGEST]th call it gives the thread up.
 *
 * The turn is a point where a cancelled caller leaves, so where it falls matters. A read gives it before it takes a piece: what a read holds would be
 * lost with it. A write gives it after its message, taken whole: before it, the sends of the others would pass a message that was sent
 * first, and inside it a cancel would cut the link. That it never falls inside is so by type: the count belongs to what a caller calls
 * ([com.ditchoom.io.ScopedSends], a connection's streams), and what writes a part of a message (a [PackingWriter], a TLS record) has none.
 *
 * A call that suspended does not set the count back. Whether it gave its thread up is not known: a wait that is answered before the caller is off
 * its thread goes on there at once. And several callers may share one count: one that waits says nothing of the thread of another. The cost is
 * one turn in [LONGEST] calls that a caller which does suspend had no need of.
 */
@InternalIoApi
class InlineRun {
    // Several callers may count at once: a count can be lost then, and the run is longer by it.
    @Volatile
    private var calls = 0

    /** Whether the others' turn is due ([giveTurn]). */
    fun owesTurn(): Boolean = calls >= LONGEST - 1

    /** A call was made, or a piece of one answered at once. */
    fun answered() {
        calls++
    }

    /** One more call: whether the others' turn comes with it ([giveTurn]); else it is counted. */
    fun turnDue(): Boolean {
        if (owesTurn()) return true
        answered()
        return false
    }

    /** Lets the other coroutines of this thread run. A tail call: it has no continuation of its own. */
    suspend fun giveTurn() {
        calls = 0
        yield()
    }

    @InternalIoApi
    companion object {
        /** The longest run of calls with no turn for the others in between. */
        const val LONGEST = 64
    }
}
