package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.socket.quic.LentBuffer
import com.ditchoom.socket.quic.LentSend
import com.ditchoom.socket.quic.StreamRoom
import com.ditchoom.socket.quic.core.stream.WriteEnd

/**
 * Takes the sender and hands [lent] over; a hand-over the queue takes at once, or refuses for good, gives the sender
 * back here and never makes the waiting loop's frame. Otherwise the sender passes, held, to [handedOver].
 */
internal suspend fun CoreSendStream.handOverFirst(
    lent: LentBuffer,
    policy: WritePolicy,
    end: WriteEnd,
): LentSend {
    if (gate.claim() == SenderClaim.Busy) return lentBusy(lent)
    return when (val first = gate.firstTry({ it === Queued.Part }) { outbox.handOver(lent, end) }) {
        is Queued.All, is Queued.Ended -> first.lent(lent, full)
        is Queued.Part -> handedOver(lent, policy, end)
    }
}

/**
 * As the sender, given back on its way out: hands [lent] over, waiting for room as it must. The buffer is the
 * stream's once handed over, the caller's in a refusal, and back in the pool when the wait for room is cancelled:
 * never two of these.
 */
private suspend fun CoreSendStream.handedOver(
    lent: LentBuffer,
    policy: WritePolicy,
    end: WriteEnd,
): LentSend {
    try {
        while (true) {
            when (val sent = outbox.handOver(lent, end)) {
                is Queued.All, is Queued.Ended -> return sent.lent(lent, full)
                is Queued.Part -> Unit
            }
            val room = releasedIfCancelled({ lent.bytes.freeIfNeeded() }) { outbox.awaitRoom(policy) }
            when (room) {
                is StreamRoom.Room -> Unit
                is StreamRoom.DeadlinePassed -> return LentSend.NotSent(lent, full)
                is StreamRoom.Over -> return LentSend.NotSent(lent, room.why)
            }
        }
    } finally {
        gate.release()
    }
}
