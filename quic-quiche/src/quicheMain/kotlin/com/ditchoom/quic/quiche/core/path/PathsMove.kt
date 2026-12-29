package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Span
import com.ditchoom.transport.network.Spread

/** What a client asked to move answers. */
internal enum class MoveAnswer {
    /** The new endpoint's path is being validated, or has no spare id to be. */
    Following,

    /** The old path was dark: quiche migrated to the new endpoint at once, its path still being validated. */
    FollowingAtOnce,

    /** The peer forbade migration: the connection cannot follow its socket, and stays. */
    Refused,

    /** The peer gave no spare id and is silent, so none can come: the connection cannot follow its socket. */
    NoUsablePath,

    /** The socket is not the one the connection awaits: an earlier ask's, given up or replaced. Nothing changes. */
    Stale,
}

/** What one serve's look at the paths found. */
internal enum class PathStep {
    Steady,
    Migrated,

    /** Quiche gave up validating the probed path, or closed it. */
    ProbeFailed,

    /** The move was given up: its path failed validation again while the carrying path kept answering. */
    Abandoned,

    /** A stranded endpoint was probed again. */
    Reprobed,

    /** The path opened ahead answered, and is kept beside the one that carries. */
    Kept,

    /** The path being validated was asked for a fresh PATH_CHALLENGE. */
    Challenged,

    /** A stranded endpoint has no spare id and the peer is silent, so none can come: the connection ends. */
    NoUsablePath,
}

/** This stranded move after another try found no path: tried again as [retry] says. */
internal fun Move.Stranded.again(retry: Retry): Move.Stranded = Move.Stranded(from, at, why, retry, toward)

/**
 * When a stranded endpoint is probed again after [failed] probes of its move found no path: one PTO of the path the
 * connection still has, doubled for each failure up to [MAX_DOUBLINGS] times, so a path that stays dark is asked less
 * often until the idle timeout ends the connection.
 */
internal fun PathFacts.retryAt(
    now: Nanos,
    failed: Int,
    pace: Pace,
): Retry = Retry(now + (basePto() shl minOf(failed, MAX_DOUBLINGS)), failed, pace, now)

/**
 * When an endpoint whose try found no path for the [failed]th time is tried again while no socket carries: one [CHALLENGE_INTERVAL_NANOS]
 * after the first, doubled for each further one up to [STANDING_DOUBLINGS] times. Timed by the new path, which has no RTT sample,
 * never by the old path's estimate, which a dead link inflates.
 */
internal fun Spread.standingRetryAt(
    now: Nanos,
    failed: Int,
): Nanos = now + of(Span(CHALLENGE_INTERVAL_NANOS shl minOf(failed - 1, STANDING_DOUBLINGS)), now).nanos

/**
 * When an ask for a second socket the loop has not answered by then is given up, so a socket waiting on a path for ever holds no move:
 * [OPEN_BOUND_NANOS] after [now], or the abandonment bound of a validation starting then ([PathFacts.cadence]) where that is longer.
 */
internal fun PathFacts.openAbandonAt(now: Nanos): Nanos = now + maxOf(OPEN_BOUND_NANOS, ABANDON_PTOS * basePto())

/** How long an open may take: 10 s, past the 7.4 s a Network.framework connection was seen to need. Giving one up sooner only starts another. */
private const val OPEN_BOUND_NANOS = 10_000_000_000L

internal const val MAX_DOUBLINGS = 4

/** As [MAX_DOUBLINGS] for an attempt that stands for want of an id while no socket carries: its retries are at most 256 s apart. */
internal const val STANDING_DOUBLINGS = 8
internal const val ABANDON_PTOS = 3
internal const val RTTVAR_FACTOR = 4

/** RFC 9002 §6.2.2's kInitialRtt: the RTT of a path with no sample, such as one being validated. */
internal const val K_INITIAL_RTT_NANOS = 333_000_000L

/**
 * How long a new path's first question waits for its answer: the PTO of a path with no RTT sample in the Initial space,
 * `kInitialRtt + 4 × kInitialRtt / 2`, as RFC 9000 §8.2.1 probes a new path no more often than an Initial is sent.
 */
internal const val CHALLENGE_INTERVAL_NANOS = K_INITIAL_RTT_NANOS + RTTVAR_FACTOR * (K_INITIAL_RTT_NANOS / 2)
