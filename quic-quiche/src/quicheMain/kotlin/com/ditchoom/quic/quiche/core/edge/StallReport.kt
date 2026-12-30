package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.conn.StallView
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.observe.CountsSeen
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlin.coroutines.resume
import kotlin.time.Duration

/**
 * Why a connection is not making progress, for a caller that stopped hearing from it: what any thread can read
 * without entering ([life], [counts]) and what the thread inside saw ([inside]). Diagnostics only.
 */
internal class StallReport(
    val life: Life,
    val counts: CountsSeen,
    val inside: InsideAnswer,
)

/** What the connection answered when asked from inside. */
internal sealed interface InsideAnswer {
    class Answered(
        val view: StallView,
    ) : InsideAnswer

    /** Nobody inside served the request within [waited]: a thread inside holds the connection, or its loop stopped serving. */
    class NoAnswer(
        val waited: Duration,
    ) : InsideAnswer

    class Ended(
        val end: ConnEnd,
    ) : InsideAnswer
}

/** Reads the stall view inside and completes [answer]; its caller races it against a bound. */
internal class StallWork(
    private val answer: CompletableDeferred<InsideAnswer>,
) : ConnWork() {
    override fun run(inside: Inside) {
        answer.complete(InsideAnswer.Answered(inside.stallView()))
    }

    override fun gone(end: ConnEnd) {
        answer.complete(InsideAnswer.Ended(end))
    }
}

/** Reads the connection's statistics inside, [on] telling which network its socket is on, and resumes the caller with them. */
internal class StatsWork(
    private val on: PeerAnswers,
    private val cont: CancellableContinuation<QuicStatsRead>,
) : ConnWork() {
    override fun run(inside: Inside) = cont.resume(inside.stats(on.network()))

    override fun gone(end: ConnEnd) = cont.resume(QuicStatsRead.Ended)
}
