package com.ditchoom.socket.quic.core.loop

import com.ditchoom.socket.loop.WriteInterest
import com.ditchoom.socket.quic.core.edge.siblingRef
import com.ditchoom.socket.quic.core.observe.LoopOnly
import com.ditchoom.socket.quic.core.udp.Sibling

/** A sibling in its poller slot: the slot's [token], and whether it may hold datagrams. Loop thread. */
@LoopOnly
internal class SiblingSeat(
    val sibling: Sibling,
    val token: Int,
) {
    var input = ReceiveInput.Maybe
        private set

    fun readable() {
        if (input != ReceiveInput.Backlog) input = ReceiveInput.Maybe
    }

    fun read(now: ReceiveInput) {
        input = now
    }
}

/** Where a server's endpoint is, once its loop placed it: the siblings' poller and slots are that loop's. */
internal sealed interface SiblingPlace {
    data object Unplaced : SiblingPlace

    class On(
        val loop: Loop,
    ) : SiblingPlace
}

/**
 * A server endpoint's [SiblingHome]: each sibling in a poller slot of its own on the endpoint's loop
 * ([LoopSlot.Member]), its write interest the listener's, and its reads the endpoint's. Loop thread.
 */
@LoopOnly
internal class SiblingSeats(
    private val endpoint: Endpoint,
) : SiblingHome {
    private var placement: SiblingPlace = SiblingPlace.Unplaced
    private val seats = ArrayList<SiblingSeat>()
    private var interest = WriteInterest.None

    fun placed(loop: Loop) {
        placement = SiblingPlace.On(loop)
    }

    override fun watch(sibling: Sibling) {
        val loop =
            when (val at = placement) {
                is SiblingPlace.On -> at.loop
                is SiblingPlace.Unplaced -> throw UnplacedSibling()
            }
        val token = loop.seatSibling(endpoint)
        val seat = SiblingSeat(sibling, token)
        try {
            loop.poller.add(siblingRef(sibling), token)
            if (interest == WriteInterest.Wanted) loop.poller.interest(token, interest)
        } catch (refused: Exception) {
            loop.poller.remove(token)
            loop.unseat(token)
            throw refused
        }
        loop.member(token, endpoint, seat)
        seats.add(seat)
    }

    override fun unwatch(sibling: Sibling) {
        val loop =
            when (val at = placement) {
                is SiblingPlace.On -> at.loop
                is SiblingPlace.Unplaced -> return
            }
        for (i in seats.indices) {
            val seat = seats[i]
            if (seat.sibling !== sibling) continue
            seats.removeAt(i)
            loop.poller.remove(seat.token)
            loop.unseat(seat.token)
            return
        }
    }

    override fun readDry(sibling: Sibling) {
        when (val at = placement) {
            is SiblingPlace.On -> at.loop.readSibling(endpoint, sibling, ReceiveInput.Maybe)
            is SiblingPlace.Unplaced -> Unit
        }
    }

    /** The listener's write interest is every sibling's: they share its device's queue. */
    fun interest(wanted: WriteInterest) {
        if (wanted == interest) return
        interest = wanted
        when (val at = placement) {
            is SiblingPlace.On -> for (seat in seats) at.loop.poller.interest(seat.token, wanted)
            is SiblingPlace.Unplaced -> Unit
        }
    }
}

/** A sibling was to be watched before its endpoint's loop placed it: no serve phase runs before then. */
internal class UnplacedSibling : IllegalStateException()
