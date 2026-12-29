@file:OptIn(com.ditchoom.sansio.EngineApi::class, com.ditchoom.transport.InternalSocketApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.http.client

import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.OwnedEnd
import com.ditchoom.transport.Placed
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The place a connection has with its owner, and whether the connection is over: one word, so that the end that counts is the end the owner
 * hears of. Any thread.
 */
internal class OwnerPlace {
    private sealed interface Standing {
        /** With no owner (yet). */
        object Unplaced : Standing

        class Held(
            val leave: (OwnedEnd) -> Unit,
        ) : Standing

        /** Over: an end was the first. */
        object Over : Standing
    }

    private val standing = AtomicReference<Standing>(Standing.Unplaced)

    /** Whether an owner has a place for it now. */
    fun isHeld(): Boolean = standing.load() is Standing.Held

    /** [owner] admitted it at [place]. */
    fun heldBy(
        owner: ConnectionScope,
        place: Placed,
    ) = held { owner.leave(place, it) }

    /** It has a place, which [leave] gives back with what it left; one that is over already leaves at once. */
    fun held(leave: (OwnedEnd) -> Unit) {
        while (true) {
            val now = standing.load()
            if (now is Standing.Over) return leave(OwnedEnd.Clean)
            if (standing.compareAndSet(now, Standing.Held(leave))) return
        }
    }

    /** The first end: [report] says what it left, to the owner too. A later one, or one beside it, left nothing more. */
    fun over(report: () -> OwnedEnd): OwnedEnd =
        when (val was = standing.exchange(Standing.Over)) {
            Standing.Over -> OwnedEnd.Clean
            Standing.Unplaced -> report()
            is Standing.Held -> report().also(was.leave)
        }
}
