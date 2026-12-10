package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.quic.quiche.core.observe.LoopOnly
import com.ditchoom.quic.quiche.core.pool.IntStack
import com.ditchoom.transport.loop.Nanos
import com.ditchoom.transport.loop.ReadyTokens

/** Whether some socket's io holds datagrams it has not handed up, which the poller cannot see. */
internal enum class Backlog { None, Held }

/** A loop's poller tokens and the slot each names; a token given back is the next one taken. Loop thread. */
@LoopOnly
internal class LoopSlots {
    private val slots = ArrayList<LoopSlot>()
    private val free = IntStack()

    val size: Int get() = slots.size

    operator fun get(token: Int): LoopSlot = slots[token]

    operator fun set(
        token: Int,
        slot: LoopSlot,
    ) {
        slots[token] = slot
    }

    /** A token naming [slot]. */
    fun take(slot: LoopSlot): Int {
        val token = free.popOr { slots.size.also { slots.add(LoopSlot.Empty) } }
        slots[token] = slot
        return token
    }

    /** [token] names nothing, and is the next taken. */
    fun giveBack(token: Int) {
        slots[token] = LoopSlot.Empty
        free.push(token)
    }

    /** Each socket [ready] names may hold datagrams; [ready] names none after. */
    fun readable(ready: ReadyTokens) {
        for (i in 0 until ready.count) {
            when (val slot = slots[ready.tokenAt(i)]) {
                is LoopSlot.Taken -> slot.endpoint.readable(Via.Carrying)
                is LoopSlot.Second -> slot.endpoint.readable(Via.Probing)
                is LoopSlot.Member -> slot.seat.readable()
                is LoopSlot.Empty -> Unit
            }
        }
        ready.clear()
    }

    /** Every connection of [loop] is served at [now] and its output sent; one that left gives its token and seat back. */
    fun serve(
        loop: Loop,
        now: Nanos,
    ): Backlog {
        var backlog = Backlog.None
        for (i in 0 until slots.size) {
            when (val slot = slots[i]) {
                is LoopSlot.Taken ->
                    when (slot.endpoint.serve(loop.poller, loop, now, loop.port)) {
                        Stay.Left -> {
                            giveBack(slot.endpoint.token)
                            loop.seatGivenBack()
                        }
                        Stay.Stays -> if (slot.endpoint.hasBacklog()) backlog = Backlog.Held
                    }
                is LoopSlot.Second, is LoopSlot.Member, is LoopSlot.Empty -> Unit
            }
        }
        return backlog
    }

    /** Empties every slot, each before [each] is handed what it held, then drops them all. */
    fun clear(each: (LoopSlot) -> Unit) {
        for (i in 0 until slots.size) {
            val slot = slots[i]
            slots[i] = LoopSlot.Empty
            each(slot)
        }
        slots.clear()
    }
}
