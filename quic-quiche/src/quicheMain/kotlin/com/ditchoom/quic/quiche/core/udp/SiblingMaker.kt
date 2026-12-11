package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.quic.quiche.core.observe.LoopOnly

/**
 * The native stack's [SocketMaker]: a wildcard [listener]'s siblings, each bound to one local address, in [slots]' table.
 * A sibling is opened, watched, read dry and only then published, so a sender never finds a socket the loop does not
 * read; it is retired in the reverse order, its descriptor closed by the last sender out. A socket of any other scope is
 * not this maker's to open ([OpenRefused.NoSiblings]). Loop thread, serve phase.
 */
@LoopOnly
internal class SiblingMaker(
    private val listener: NativeSocket,
    private val slots: SocketSlots,
) : SocketMaker {
    private val held = ArrayList<Sibling>()

    override fun open(
        scope: SocketScope,
        parent: SocketTicket,
        home: SiblingHome,
    ): PlannerAnswer.ToOpen {
        val address =
            when (scope) {
                is SocketScope.Local -> scope.address
                is SocketScope.Wildcard, is SocketScope.Tuple -> return NOT_HERE
            }
        val ticket =
            when (val reserved = slots.reserve()) {
                is Reserve.Taken -> reserved.ticket
                is Reserve.Full -> return FULL
            }
        val opened =
            when (val sibling = listener.openSibling(address)) {
                is SiblingOpened.Opened -> sibling
                is SiblingOpened.Refused -> {
                    slots.release(ticket)
                    return PlannerAnswer.Refused(OpenRefused.ByPlatform(sibling.refusal))
                }
            }
        val cell = slots.cellOf(opened.fd)
        val sibling = Sibling(ticket, cell, ArrivedOn.At(opened.bound))
        when (val watch = home.watch(sibling)) {
            is Watch.Watched -> held.add(sibling)
            // A sibling the poller cannot watch would hold its address's datagrams unread: it closes, the listener keeps them.
            is Watch.Refused -> return unwatched(ticket, cell, PlannerAnswer.Refused(OpenRefused.ByPlatform(watch.refusal)))
            is Watch.NoLoop -> return unwatched(ticket, cell, NOT_HERE)
        }
        slots.place(SocketSlot.Held(ticket, cell, SocketScope.Local(opened.bound), opened.bound.family))
        return PlannerAnswer.Opened(ticket)
    }

    override fun retire(
        ticket: SocketTicket,
        home: SiblingHome,
    ) {
        for (i in held.indices) {
            val sibling = held[i]
            if (sibling.ticket != ticket) continue
            held.removeAt(i)
            // What reached it before it left the poller is the demux's; what arrives after goes to the listener.
            home.unwatch(sibling)
            slots.retire(ticket)
            return
        }
    }

    private fun unwatched(
        ticket: SocketTicket,
        cell: DescriptorCell,
        refused: PlannerAnswer.Refused,
    ): PlannerAnswer.Refused {
        cell.retire()
        slots.release(ticket)
        return refused
    }

    private companion object {
        val NOT_HERE = PlannerAnswer.Refused(OpenRefused.NoSiblings)
        val FULL = PlannerAnswer.Refused(OpenRefused.SetFull)
    }
}
