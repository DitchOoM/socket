package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.Published
import com.ditchoom.io.loop.Span
import com.ditchoom.network.NetworkId
import com.ditchoom.quic.PeerAnswering
import com.ditchoom.quic.QuicPathEnds
import com.ditchoom.quic.quiche.core.conn.CarriedCell
import com.ditchoom.quic.quiche.core.path.Silence
import com.ditchoom.quic.quiche.toSocketAddress
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.TimeSource

/** Whether a connection's peer answers, as the application reads it ([asRead]), and which network its socket is on ([network]). */
internal sealed interface PeerAnswers {
    sealed interface NotWatched : PeerAnswers

    /** A server's. */
    data object OfAServer : NotWatched

    /** A client's that does not judge its path. */
    class OfAClient(
        val carried: CarriedCell,
    ) : NotWatched

    companion object {
        /** A client's, whose silence is judged as [silence] says, its socket the one [carried] tells. */
        fun of(
            silence: Silence,
            carried: CarriedCell,
            marks: TimeSource,
        ): PeerAnswers =
            when (silence) {
                Silence.On -> WatchedAnswers(carried, marks)
                Silence.Off -> OfAClient(carried)
            }
    }
}

/** One for all connections that watch nothing: nobody writes it. */
private val NOBODY_WATCHES: StateFlow<PeerAnswering> = MutableStateFlow(PeerAnswering.NotWatched)

internal fun PeerAnswers.asRead(): StateFlow<PeerAnswering> =
    when (this) {
        is WatchedAnswers -> now
        is PeerAnswers.NotWatched -> NOBODY_WATCHES
    }

/** The network of the socket that carries the connection. Nobody tells a server which of its networks a client came by. */
internal fun PeerAnswers.network(): NetworkId =
    when (this) {
        is WatchedAnswers -> carried.read().network
        is PeerAnswers.OfAClient -> carried.read().network
        is PeerAnswers.OfAServer -> NetworkId.Unidentified
    }

/** A watching client's: [silent] and [answers] are called inside, in turn, and it is read on any thread. */
@Published
internal class WatchedAnswers(
    val carried: CarriedCell,
    private val marks: TimeSource,
) : PeerAnswers {
    private val told = MutableStateFlow<PeerAnswering>(PeerAnswering.Yes)
    val now: StateFlow<PeerAnswering> get() = told

    fun silent(
        local: PeerKey,
        remote: PeerKey,
        silentFor: Span,
    ) {
        val path = QuicPathEnds(local.toSocketAddress(), remote.toSocketAddress(), network())
        told.value = PeerAnswering.NotSince(marks.markNow() - silentFor.nanos.nanoseconds, path)
    }

    /** The peer answers again; how long after it was first asked. */
    fun answers(): Duration {
        val was = told.value
        told.value = PeerAnswering.Yes
        return if (was is PeerAnswering.NotSince) was.since.elapsedNow() else Duration.ZERO
    }
}
