@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Published
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * Whether the peer may send stream data on the connection, and for how long in all it might not: what it sent and nobody read counts
 * against one window for all streams. Whoever is inside [look]s once a serve; any thread asks.
 */
@Published
internal class ReceiveRoom(
    private val q: QuicheConnRef,
) {
    private sealed interface Room {
        class Given(
            val heldBack: Long,
        ) : Room {
            companion object {
                /** The one value of every connection whose peer always had room. */
                val Always = Given(0)
            }
        }

        /** None [since], and for [before] in all until then. */
        class None(
            val since: Nanos,
            val before: Long,
        ) : Room
    }

    private val room = AtomicReference<Room>(Room.Given.Always)

    /** Inside. */
    fun look(now: Nanos) {
        val none = q.api.connRecvRoom(q.handle) == 0L
        when (val was = room.load()) {
            is Room.None -> if (!none) room.store(Room.Given(was.until(now)))
            is Room.Given -> if (none) room.store(Room.None(now, was.heldBack))
        }
    }

    private fun Room.None.until(now: Nanos): Long = before + (now.value - since.value).coerceAtLeast(0L)

    /** For how long in all, until [now], the peer had no room. */
    fun heldBack(now: Nanos): Duration =
        when (val room = room.load()) {
            is Room.Given -> room.heldBack
            is Room.None -> room.until(now)
        }.nanoseconds

    fun givesRoom(): Boolean = room.load() is Room.Given
}
