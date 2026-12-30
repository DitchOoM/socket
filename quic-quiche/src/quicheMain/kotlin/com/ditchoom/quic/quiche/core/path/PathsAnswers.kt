@file:Suppress("ktlint:standard:filename")

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Span

/** What the application was last told. */
private sealed interface Said {
    data object Answering : Said

    /** That the peer does not answer on the path from [local], asked for the first time at [since]. */
    class Silent(
        val local: PeerKey,
        val since: Nanos,
    ) : Said
}

/**
 * What the application was told of the peer: that it does not answer, once the path that carries is silent ([PathSilence]), and that it answers
 * again. It has no timer of its own: it reads what the silence came to, after each event.
 *
 * Nothing is told of a silence that is over before anybody could notice it: where a second path works, which takes over at once, not until twice
 * the time a silence takes; and a socket that went, the client's own loss, only once it was gone for as long as the peer is given to answer.
 *
 * One silence is told once for each path that carried in it: a connection that moved without an answer says so of the path it is on, once that one is
 * silent too, and of the time since the peer was first asked.
 */
@Confined
internal class AnswersTold(
    private val silence: PathSilence,
) {
    private var said: Said = Said.Answering

    fun tell(
        now: Nanos,
        machine: ClientMachine,
        home: PathHome,
    ) {
        when (silence.now()) {
            is PathNews.Silent -> {
                val was = said
                val local = machine.carrying.key
                // A socket that went is of the path that was told; the one after it is judged once it carries.
                if (was is Said.Silent && (was.local == local || silence.withoutSocket())) return
                val silentFor = silence.silentFor(now)
                if (silentFor < waited(machine)) return
                val since = if (was is Said.Silent) was.since else Nanos(now.value - silentFor.nanos)
                said = Said.Silent(local, since)
                home.run(now, PathCommand.TellSilent(local, Span(now.value - since.value)))
            }
            is PathNews.Answering -> {
                if (said is Said.Answering) return
                said = Said.Answering
                home.run(now, PathCommand.TellAnswering)
            }
            is PathNews.Unheard, is PathNews.Late -> Unit
        }
    }

    private fun waited(machine: ClientMachine): Span =
        when {
            machine.spareWorks() -> TAKEN_OVER_WITHIN
            silence.withoutSocket() -> SilenceThreshold.SHIPPED.patience
            else -> Span(0L)
        }

    private companion object {
        val TAKEN_OVER_WITHIN = Span(2 * SilenceThreshold.SHIPPED.patience.nanos)
    }
}
