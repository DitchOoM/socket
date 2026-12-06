package com.ditchoom.socket.quic.core.udp

import com.ditchoom.socket.quic.SocketRefusal
import com.ditchoom.socket.quic.core.loop.SiblingHome
import com.ditchoom.socket.quic.core.loop.SocketMaker
import com.ditchoom.socket.quic.core.observe.LoopOnly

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
        try {
            home.watch(sibling)
        } catch (refused: Exception) {
            // A sibling the poller cannot watch would hold its address's datagrams unread: the listener keeps them.
            cell.retire()
            slots.release(ticket)
            return PlannerAnswer.Refused(OpenRefused.ByPlatform(refusalOf(refused)))
        }
        held.add(sibling)
        home.readDry(sibling)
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
            home.unwatch(sibling)
            // What reached it before it left the poller is the demux's; what arrives after goes to the listener.
            home.readDry(sibling)
            slots.retire(ticket)
            return
        }
    }

    private companion object {
        val NOT_HERE = PlannerAnswer.Refused(OpenRefused.NoSiblings)
        val FULL = PlannerAnswer.Refused(OpenRefused.SetFull)

        fun refusalOf(thrown: Exception): SocketRefusal =
            when (thrown) {
                is com.ditchoom.socket.quic.NativeSocketRefusal -> thrown.refusal
                else -> SocketRefusal.Unmapped
            }
    }
}
