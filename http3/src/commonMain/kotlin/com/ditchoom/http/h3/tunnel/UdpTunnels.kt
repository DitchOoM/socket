@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.http.h3.tunnel

import kotlinx.coroutines.CompletableDeferred
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** The UDP tunnels of one connection: how many there are, and all of them when the connection closes. Any thread calls. */
internal class UdpTunnels {
    /** One tunnel's place, from before its target is resolved until its stream has its end. */
    class Place {
        val core = CompletableDeferred<TunnelCore>()
    }

    /** Whether tunnels are let in. */
    private sealed interface Door {
        data object Open : Door

        /** None is; [empty] once the last one left. */
        class Closed(
            val empty: CompletableDeferred<Unit>,
        ) : Door
    }

    private class Now(
        val places: List<Place>,
        val door: Door,
    )

    private val now = AtomicReference(Now(emptyList(), Door.Open))

    val size: Int get() = now.load().places.size

    /** Takes a place among at most [limit]. */
    fun enter(limit: Int): TunnelEntry {
        val place = Place()
        while (true) {
            val seen = now.load()
            if (seen.door is Door.Closed) return TunnelEntry.Closing
            if (seen.places.size >= limit) return TunnelEntry.Full
            if (now.compareAndSet(seen, Now(seen.places + place, seen.door))) return TunnelEntry.Entered(place)
        }
    }

    fun leave(place: Place) {
        while (true) {
            val seen = now.load()
            val left = Now(seen.places.filter { it !== place }, seen.door)
            if (!now.compareAndSet(seen, left)) continue
            val door = left.door
            if (left.places.isEmpty() && door is Door.Closed) door.empty.complete(Unit)
            return
        }
    }

    /** Lets no tunnel in any more, ends the ones there are, and returns once each has its end on the wire. */
    suspend fun endAll() {
        val mine = Door.Closed(CompletableDeferred())
        while (true) {
            val seen = now.load()
            val door =
                when (val stands = seen.door) {
                    Door.Open -> mine
                    is Door.Closed -> stands
                }
            if (!now.compareAndSet(seen, Now(seen.places, door))) continue
            if (seen.places.isEmpty()) return
            // A place whose tunnel is still being made hears it as the tunnel begins.
            for (place in seen.places) place.core.invokeOnCompletion { if (it == null) place.settleClosing() }
            return door.empty.await()
        }
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
private fun UdpTunnels.Place.settleClosing() = core.getCompleted().settle(TunnelOver.ConnectionClosing)

/** What [UdpTunnels.enter] answered. */
internal sealed interface TunnelEntry {
    class Entered(
        val place: UdpTunnels.Place,
    ) : TunnelEntry

    /** The connection carries as many tunnels as it may. */
    data object Full : TunnelEntry

    /** The connection is closing. */
    data object Closing : TunnelEntry
}
