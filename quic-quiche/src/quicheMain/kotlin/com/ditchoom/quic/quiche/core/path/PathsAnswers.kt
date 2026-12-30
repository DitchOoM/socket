@file:Suppress("ktlint:standard:filename")

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Span

/**
 * What the application was told of the peer: that it does not answer, once the path that carries is silent ([PathSilence]), and that it answers
 * again. It has no timer of its own: it reads what the silence came to, after each event.
 *
 * Nothing is told of a silence that is over before anybody could notice it: where a second path works, which takes over at once, not until twice
 * the time a silence takes; and a socket that went, the client's own loss, only once it was gone for as long as the peer is given to answer.
 */
@Confined
internal class AnswersTold(
    private val silence: PathSilence,
) {
    private enum class Said { Answering, Silent }

    private var said = Said.Answering

    fun tell(
        now: Nanos,
        machine: ClientMachine,
        home: PathHome,
    ) {
        when (silence.now()) {
            is PathNews.Silent -> {
                if (said == Said.Silent) return
                val silentFor = silence.silentFor(now)
                if (silentFor < waited(machine)) return
                said = Said.Silent
                home.run(now, PathCommand.TellSilent(machine.carrying.key, silentFor))
            }
            is PathNews.Answering -> {
                if (said == Said.Answering) return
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
