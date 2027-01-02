@file:Suppress("ktlint:standard:filename") // rule Q names the file path/Paths*: what is asked of quiche is read here.

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.PATH_ANSWERED_TO
import com.ditchoom.quic.quiche.PATH_NEXT_NUMBER
import com.ditchoom.quic.quiche.PeerMigrationPermission
import com.ditchoom.quic.quiche.QuicPathStats
import com.ditchoom.quic.quiche.QuichePathEventType
import com.ditchoom.quic.quiche.connPeerMigrationPermission
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** What quiche's path events said of one path since they were last read. */
internal enum class PathVerdict {
    Validated,

    /** Quiche gave up validating the path, or closed it. */
    Failed,

    /** Nothing that decides the path. */
    Undecided,

    /** The connection's memory has no address, so no event can be read. */
    Unreadable,
}

/**
 * A client connection's reader of quiche's path events: they are consumed in order, and those of other paths are
 * dropped. Its native memory is made the first time it reads and freed with [free]. Inside the connection only.
 */
@Confined
internal class PathEvents(
    private val q: QuicheConnRef,
    private val factory: BufferFactory,
) {
    private var memory: EventMemory = EventMemory.None

    /** Reads every event quiche holds and answers the first that decides the path from [local]. */
    fun verdict(local: PeerKey): PathVerdict {
        val scratch =
            when (val held = memory) {
                is EventMemory.Held -> held.scratch
                is EventMemory.None ->
                    when (val taken = EventScratch.of(factory)) {
                        is EventsTaken.Taken -> taken.scratch.also { memory = EventMemory.Held(it) }
                        is EventsTaken.NotNative -> return PathVerdict.Unreadable
                    }
            }
        while (true) {
            val type =
                when (val news = scratch.next(q)) {
                    is EventNext.Event -> news.type
                    is EventNext.Drained -> return PathVerdict.Undecided
                }
            if (!q.addressIs(scratch.local, local)) continue
            if (type == QuichePathEventType.Validated) return PathVerdict.Validated
            if (type == QuichePathEventType.FailedValidation || type == QuichePathEventType.Closed) return PathVerdict.Failed
        }
    }

    fun free() {
        when (val held = memory) {
            is EventMemory.Held -> held.scratch.free()
            is EventMemory.None -> Unit
        }
    }
}

/** What a client's machine reads of quiche for [q]'s connection. */
@Confined
internal class QuicheFacts(
    private val q: QuicheConnRef,
    private val events: PathEvents,
) : PathFacts {
    /** Whether the connection holds several paths, held here for its [ClientPaths] too. */
    var held: PathsHeld = PathsHeld.One
        private set

    fun holds(several: PathsHeld.Several) {
        held = several
    }

    override fun agreed(): Agreed = q.agreed()

    override fun standing(end: PathEnd): EndStanding =
        when (val now = held) {
            is PathsHeld.One -> EndStanding.Gone
            is PathsHeld.Several -> now.paths.standing(end)
        }

    override fun spareIds(): Long =
        when (val now = held) {
            is PathsHeld.One -> q.api.connAvailableDcids(q.handle)
            is PathsHeld.Several -> now.paths.spare()
        }

    override fun openable(): Long =
        when (val now = held) {
            is PathsHeld.One -> 0L
            is PathsHeld.Several -> now.paths.openable()
        }

    override fun permission(): PeerMigrationPermission = q.api.connPeerMigrationPermission(q.handle)

    override fun basePto(): Long = q.activeBasePto()

    override fun cadence(
        now: Nanos,
        pace: Pace,
    ): Cadence = q.cadenceFrom(now, pace)

    override fun questions(): Questions = q.questions()

    override fun verdict(end: PathEnd): PathVerdict {
        val said = events.verdict(end.key)
        return when (val now = held) {
            is PathsHeld.One -> said
            // One that was proven before the move is told of by no event.
            is PathsHeld.Several ->
                when (now.paths.standing(end)) {
                    EndStanding.Works -> PathVerdict.Validated
                    EndStanding.Silent, EndStanding.Unproven, EndStanding.Gone -> said
                }
        }
    }

    override fun activeProbes(): ActiveProbes = ActiveProbes(q.api.connActivePathProbes(q.handle))

    override fun activeRttNanos(): Long = q.api.connActivePathRttNanos(q.handle)

    override fun ackedBytes(): Long = q.api.connAckedBytes(q.handle)

    override fun nextPacket(): Long = q.api.connPathAnswers(q.handle, PATH_NEXT_NUMBER)

    override fun answeredTo(): Long = q.api.connPathAnswers(q.handle, PATH_ANSWERED_TO)

    override fun peerTerms(): PeerTerms = peerTermsOf(q.api.connPeerTransportParams(q.handle))
}

/**
 * The timers of a validation starting at [now] with a question to a path asked at [pace] before, abandoned at three
 * times the larger of the two paths' PTOs (RFC 9000 §8.2.4). Each PTO is RFC 9002 §6.2.1's base PTO, without the
 * doubling for each expiry: after an outage that doubling is the outage's length, not the path's. The path being
 * validated is the one that is neither active nor validated; until it has an RTT sample its PTO and round trip are
 * those of kInitialRtt. Reads quiche's statistics, which allocates: once per validation.
 */
private fun QuicheConnRef.cadenceFrom(
    now: Nanos,
    pace: Pace,
): Cadence {
    var activePto = NEW_PATH_PTO_NANOS
    var sampledPto = 0L
    var sampledRtt = 0L
    var index = 0L
    while (index < MOST_PATHS) {
        val stats = api.connPathStats(handle, index++) ?: break
        if (stats.active) {
            activePto = basePto(stats)
        } else if (stats.validationState != QUICHE_PATH_VALIDATED && stats.minRtt > Duration.ZERO) {
            sampledPto = maxOf(sampledPto, basePto(stats))
            sampledRtt = maxOf(sampledRtt, stats.rtt.inWholeNanoseconds)
        }
    }
    val newPto = if (sampledPto > 0L) sampledPto else NEW_PATH_PTO_NANOS
    val newRtt = if (sampledRtt > 0L) sampledRtt else K_INITIAL_RTT_NANOS
    return Cadence(pace.asked(now, questions().withOneMore()), now + ABANDON_PTOS * maxOf(activePto, newPto), newRtt, now)
}

/** The base PTO of the path the connection is active on, or kInitialRtt's when quiche reports none. */
internal fun QuicheConnRef.activeBasePto(): Long {
    var index = 0L
    while (index < MOST_PATHS) {
        val stats = api.connPathStats(handle, index++) ?: break
        if (stats.active) return basePto(stats)
    }
    return NEW_PATH_PTO_NANOS
}

/** RFC 9002 §6.2.1's PTO from the path's RTT estimate, before any doubling. */
private fun basePto(stats: QuicPathStats): Long =
    (stats.rtt + maxOf(stats.rttvar * RTTVAR_FACTOR, GRANULARITY) + MAX_ACK_DELAY).inWholeNanoseconds

/** What quiche sent on the path being validated: the one that carries if it is not validated, else those that neither carry nor are. */
private fun QuicheConnRef.questions(): Questions {
    var sent = 0L
    var received = 0L
    var index = 0L
    while (index < MOST_PATHS) {
        val stats = api.connPathStats(handle, index++) ?: break
        if (stats.validationState == QUICHE_PATH_VALIDATED) continue
        if (stats.active) return Questions(stats.totalPtoCount, stats.recv, each = 0L)
        sent += stats.sent
        received += stats.recv
    }
    return Questions(sent - received, received)
}

/** How many of quiche's paths are read: its own limit on a client's concurrent paths is far below it. */
private const val MOST_PATHS = 16L

private val GRANULARITY = 1.milliseconds
private val MAX_ACK_DELAY = 25.milliseconds

/** The PTO of a new path with no RTT sample in the application space: [CHALLENGE_INTERVAL_NANOS] plus the ack delay. */
private val NEW_PATH_PTO_NANOS = CHALLENGE_INTERVAL_NANOS + MAX_ACK_DELAY.inWholeNanoseconds
