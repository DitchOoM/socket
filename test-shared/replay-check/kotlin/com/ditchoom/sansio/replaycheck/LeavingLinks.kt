package com.ditchoom.sansio.replaycheck

import com.ditchoom.buffer.writeText
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Carrier
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Want
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.suspendCoroutine

/**
 * [to], where a dial is over as soon as the session is done with its link, while the link goes on without it: a peer that sends a word
 * starting with `X` broke the rules, the session dials again, and the old link still says `BYE;`, drops what comes, and ends in its
 * own time. So two links of one session are open at once.
 */
class LeavingLinks(
    private val to: Transport,
) : Transport by to {
    override suspend fun run(session: Driven): Failure =
        suspendCoroutine { dial ->
            val leaving = Leaving(dial)
            val carrier = Carrier { above, _ -> LeavableLink(above) { leaving.over(Result.success(End.WeFinished)) } }
            suspend { to.run(session.under(carrier)) }.startCoroutine(Continuation(dial.context, leaving::over))
        }

    /** The first answer is the dial's; what the link says later is nobody's. */
    private class Leaving(
        private val dial: Continuation<Failure>,
    ) {
        private var answered = false

        fun over(end: Result<Failure>) {
            if (answered) return
            answered = true
            end.fold(dial::resume, dial::resumeWithException)
        }
    }
}

private class LeavableLink(
    private val above: Machine,
    private val leave: () -> Unit,
) : Machine {
    private enum class Holder { Session, Owed, Said }

    private var holder = Holder.Session

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        val bytes = input.bytes
        if (holder == Holder.Session) {
            if (bytes.remaining() == 0 || bytes[bytes.position()] != BROKEN) return above.onBytes(input, mark, now)
            holder = Holder.Owed
            above.onEnd(End.WeFinished, now)
            leave()
        }
        bytes.position(bytes.limit())
        return Want.stop(EndCode.None)
    }

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        if (holder == Holder.Session) return above.onFlush(out, now)
        if (holder == Holder.Owed && out.buffer().remaining() >= GOODBYE.length) {
            out.buffer().writeText(GOODBYE)
            out.cut(Mark.Finished)
            holder = Holder.Said
        }
        return Next.Idle
    }

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) {
        if (holder == Holder.Session) above.onEnd(end, now)
    }

    private companion object {
        const val BROKEN = 'X'.code.toByte()
        const val GOODBYE = "BYE;"
    }
}
