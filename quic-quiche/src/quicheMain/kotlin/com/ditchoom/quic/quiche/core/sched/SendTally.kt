package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.observe.CallerCounts
import com.ditchoom.quic.quiche.core.observe.LoopCounts
import com.ditchoom.quic.quiche.core.udp.SendRefusal
import com.ditchoom.quic.quiche.core.udp.SocketErrors
import com.ditchoom.transport.loop.LoopPort

/** Which thread sends: the loop, or a caller from its lane. */
internal enum class Who { Loop, Caller }

/** Where a socket's sends are counted: its [ledger], its [errors]' run of refusals, and the sender's counts. */
internal class SendTally(
    private val ledger: SendLedger,
    private val errors: SocketErrors,
    private val loopCounts: LoopCounts,
    private val callerCounts: CallerCounts,
    private val port: LoopPort<LoopWork, ConnEnd>,
) {
    /** [who] handed [count] datagrams to the network. */
    fun sent(
        who: Who,
        count: Int,
    ) {
        if (count == 0) return
        errors.taken()
        ledger.taken()
        when (who) {
            Who.Loop -> loopCounts.sent(count)
            Who.Caller -> callerCounts.sent(count)
        }
    }

    /** A caller's send that drew the socket's first refusal wakes the loop, which hands the news on in its next serve. */
    fun refused(
        who: Who,
        why: SendRefusal,
    ) {
        when (ledger.refused(why)) {
            FirstRefusal.First ->
                when (who) {
                    Who.Caller -> port.poke()
                    Who.Loop -> Unit
                }
            FirstRefusal.Again -> Unit
        }
    }
}
