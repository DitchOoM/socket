@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.FailingRead
import com.ditchoom.io.datagram.FailingReads
import com.ditchoom.io.datagram.ReadPause
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.Job

/**
 * The pauses of a channel's receiver after reads that failed without a word that the socket is gone ([ReadPause]), on
 * the monotonic clock. A close ends the pause at once. The wait is the clock's one wake for all of them ([PauseTimer]).
 */
internal class FailedReads(
    clocks: Clocks = Clocks.System,
    private val timer: PauseTimer = PauseTimer.of(clocks),
) {
    private val clock = clocks.monotonic
    private val pause = ReadPause()
    private val closed = Job()

    /** A read failed with [why]: suspends until the next one is due, or the channel is closed. A failure that lasts is told once ([FailingReads]). */
    suspend fun rest(why: DatagramRefusal.NotNow) {
        val now = clock.now()
        val due = Nanos(now.raw + pause.failed(now).inWholeNanoseconds)
        if (pause.lasts == ReadPause.Lasts.SinceNow) FailingReads.report(FailingRead(why, pause.failures))
        timer.restUntil(due, closed)
        pause.readsAgain(clock.now())
    }

    /** Suspends until [next] may be made. */
    suspend fun restBefore(next: NextRead) =
        when (next) {
            NextRead.AtOnce -> Unit
            is NextRead.AfterAPause -> rest(next.why)
        }

    /** A datagram came. */
    fun took() = pause.took()

    /** Any thread: the channel is closed. */
    fun close() {
        closed.complete()
    }
}

/** When a receiver whose read brought nothing reads again. */
internal sealed interface NextRead {
    data object AtOnce : NextRead

    /** The read failed with [why], which may be the next one's answer too. */
    class AfterAPause(
        val why: DatagramRefusal.NotNow,
    ) : NextRead
}
