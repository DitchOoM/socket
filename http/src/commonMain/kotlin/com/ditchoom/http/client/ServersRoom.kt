package com.ditchoom.http.client

import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.ProtocolSession
import com.ditchoom.sansio.Session
import kotlin.concurrent.atomics.AtomicReference

/**
 * Whether anything the server of one connection sends is read, and so whose time it is: while the answers that the app does not read take all
 * the memory the link may read into, nothing the server does can arrive, and the server's time stands still ([ServersTurn]).
 */
internal class ServersRoom {
    private val room = AtomicReference<Room>(Room.Given(0))

    /** Whether anything the server sends is read, and how long in all it was not before that. */
    private sealed interface Room {
        class Given(
            val shutFor: Long,
        ) : Room

        /** The server's time stands at [stands] since. */
        class Shut(
            val stands: Long,
        ) : Room
    }

    /** The server's time at [now]. Any thread. */
    fun serversTime(now: Long): Long =
        when (val room = room.load()) {
            is Room.Given -> now - room.shutFor
            is Room.Shut -> room.stands
        }

    /** Whether what it sends is read. Any thread. */
    fun isGiven(): Boolean = room.load() is Room.Given

    /** What the lane's [out] says of its reads at [now]. The lane alone moves it. */
    fun look(
        out: Outlet,
        now: Nanos,
    ) {
        val starved = out.readsStarved
        when (val before = room.load()) {
            is Room.Given -> if (starved) room.store(Room.Shut(now.raw - before.shutFor))
            is Room.Shut -> if (!starved) room.store(Room.Given(now.raw - before.stands))
        }
    }
}

/** [session] as it is, its connection's room for the server told to [room]. */
internal class RoomWatched(
    private val session: ProtocolSession,
    private val room: ServersRoom,
) : ProtocolSession by session {
    override fun machine(
        session: Session,
        link: LinkAttempt,
    ): Machine = Watched(this.session.machine(session, link))

    private inner class Watched(
        private val inner: Machine,
    ) : Machine by inner {
        // The lane runs a flush when its reads stop and one when they go on.
        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            room.look(out, now)
            return inner.onFlush(out, now)
        }
    }
}
