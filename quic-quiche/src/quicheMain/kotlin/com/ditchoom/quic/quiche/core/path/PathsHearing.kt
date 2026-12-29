package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos

/** What a client last heard of its peer: the datagrams that had reached its socket ([recv]), as of [at]. */
internal class Heard(
    val recv: Long,
    val at: Nanos,
)

/** This observation, renewed when datagrams have reached the socket since it was taken ([arrived] in all) at [now]. */
internal fun Heard.observe(
    arrived: Long,
    now: Nanos,
): Heard = if (arrived != recv) Heard(arrived, now) else this

/**
 * Whether a peer that has not handed out a spare connection id still can. A spare arrives as a NEW_CONNECTION_ID over a
 * path that carries frames, so a peer heard from lately can still send one, and the move waits for it; a peer silent for
 * longer than the abandonment window of a path validation (RFC 9000 §8.2.4, three PTOs) cannot, and the move is final.
 * An id is never reused on another path (RFC 9000 §9.5).
 */
internal sealed interface Hearing {
    /** Datagrams arrived since the observation, or not yet for the window: an id may still come. */
    data object Alive : Hearing

    /** Nothing arrived for the window since the observation: no id can come. */
    data object Dark : Hearing
}

/** Whether this refusal ends the move: there is no spare connection id (not another reason that may pass) and none can come. */
internal fun PathAnswer.Refused.endsMove(hearing: Hearing): Boolean = noSpareId && hearing is Hearing.Dark

/** Whether datagrams reached the socket since the last observation. */
internal enum class Observed { Renewed, Unchanged }

/** What a client hears of its peer: the datagrams that reach its socket, and when it last observed them. Inside only. */
@Confined
internal class PeerHearing(
    private val facts: PathFacts,
) {
    private var heard = Heard(0L, Nanos(0L))
    private var arrived = 0L

    /** A datagram reached the socket. */
    fun arrived() {
        arrived++
    }

    /** The datagrams that reached the socket in all. */
    fun arrivals(): Long = arrived

    /** How the peer is heard at [now] against the last observation, which is then renewed if datagrams arrived. */
    fun judge(now: Nanos): Hearing {
        val dark = arrived == heard.recv && now.value - heard.at.value >= ABANDON_PTOS * facts.basePto()
        heard = heard.observe(arrived, now)
        return if (dark) Hearing.Dark else Hearing.Alive
    }

    /** Renews the observation at [now] if datagrams arrived since it was taken. */
    fun observe(now: Nanos): Observed {
        if (arrived == heard.recv) return Observed.Unchanged
        heard = heard.observe(arrived, now)
        return Observed.Renewed
    }

    /** Nobody listened for a while until [now]: the peer is observed from here. */
    fun unattended(now: Nanos) {
        heard = Heard(arrived, now)
    }

    /** When the peer is [Hearing.Dark] if nothing arrives after the last observation. */
    fun darkAt(): Nanos = Nanos(heard.at.value + ABANDON_PTOS * facts.basePto())
}
