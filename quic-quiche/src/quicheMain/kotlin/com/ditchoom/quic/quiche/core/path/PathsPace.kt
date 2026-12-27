package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Span
import com.ditchoom.quic.quiche.core.life.QuicheConnRef

/**
 * How often a path under test is asked, over all validations of it: when the next question is due, however the last one ended.
 *
 * RFC 9000 §8.2.1: a path is asked no more often than an Initial would be sent. That is two datagrams for each expiry of a timer
 * that doubles (RFC 9002 §6.2.4), after 1, 3, 7 and 15 of its first length. Sent together they are lost together, so the second one
 * waits for the middle of the time to the next expiry: 0, 1, 2, 3, 5, 7, 11, 15, 23, 31, and from there on one for each
 * 2^[MAX_DOUBLINGS]. Quiche's own questions count ([Questions]). Silence never begins the count again, only a sign does: a report of
 * the system's ([reported]) or a packet of the peer's on the path ([heard]). After a packet the next question still waits for the answer to
 * the last.
 *
 * After a report it does not: the last one may have been lost a moment before the path carried again, so one leaves at once. Two that reports
 * ask are a first wait apart, and one owed is the only one owed. So however many reports come, each first wait sees two questions at most, one a
 * report's and one the timer's, the two datagrams of an expiry whose timer was set back; and reports closer than that have one in each.
 */
internal class Pace private constructor(
    private val askedAt: Nanos,
    /** When a report's question was asked, or, where this is later than [askedAt], is due. */
    private val hurriedAt: Nanos,
    /** The questions since the last sign, that of [askedAt] among them. */
    val questions: Int,
    /** What the path had been sent, the question of [askedAt] with it, and had received. */
    private val seen: Questions,
) {
    /** Whose turn the next question is. */
    val turn: Asks = if (hurriedAt > askedAt) Asks.Report else Asks.Timer

    val next: Nanos =
        when (turn) {
            Asks.Report -> hurriedAt
            Asks.Timer -> askedAt + (ASK_AGAIN_NANOS shl minOf(maxOf(questions - 2, 0) / 2, MAX_DOUBLINGS))
        }

    /** Whether quiche asked the path itself since the last question counted here, in place of the next: never of one a report has asked, which that was before. */
    fun askedByQuiche(now: Questions): Boolean =
        when (turn) {
            Asks.Report -> false
            Asks.Timer -> now.sent > seen.sent
        }

    /** The path asked at [now], [seen] with that question. */
    fun asked(
        now: Nanos,
        seen: Questions,
    ): Pace = Pace(now, hurriedAt, questions + 1, seen)

    /** Whether a sign of the path would change anything: not before it was asked again. */
    fun hopes(): Hopes = if (questions <= 1) Hopes.High else Hopes.Lower

    /** The system said something of its network at [now]: the pace begins again, with a question at once, or a first wait after the last report's. */
    fun reported(now: Nanos): Pace =
        when (turn) {
            Asks.Report -> Pace(askedAt, hurriedAt, 0, seen)
            Asks.Timer -> Pace(askedAt, later(now, hurriedAt + ASK_AGAIN_NANOS), 0, seen)
        }

    /** With what the [path] has been sent and has received since: a packet of the peer's there is a sign. */
    fun heard(path: Questions): Pace = if (path.received > seen.received) Pace(askedAt, hurriedAt, 0, path.answering(seen)) else this

    /** Of a path whose questions quiche counts another way from now on, [now] so far. */
    fun counting(now: Questions): Pace = Pace(askedAt, hurriedAt, questions, now)

    companion object {
        /** Of a path nobody has asked by [now]. */
        fun begins(now: Nanos): Pace = Nanos(now.value - ASK_AGAIN_NANOS).let { Pace(it, it, 0, Questions(sent = 0L, received = 0L)) }
    }
}

/** What has a path under test asked next. */
internal enum class Asks { Timer, Report }

/** How soon an answer of a path under test is hoped for. */
internal enum class Hopes { High, Lower }

/**
 * When a stranded client probes its endpoint again, how many probes of the move have found no path, and the [pace] of its path's questions,
 * those by [since] counted.
 */
internal class Retry(
    val due: Nanos,
    val failed: Int,
    val pace: Pace,
    private val since: Nanos,
) {
    /** The pace with a question that quiche asked by itself since, [seen] with that one: no sooner than [since], and nobody knows when. */
    fun askedByQuiche(seen: Questions): Pace = pace.asked(since, seen)

    /** The same, with the questions at [pace], its next no later than that asks. */
    fun at(pace: Pace): Retry = Retry(if (pace.next < due) pace.next else due, failed, pace, since)

    /**
     * Whether the path was asked often enough, in validations enough, to say that it does not work. A link that loses three of ten datagrams each
     * way loses eight questions or their answers once in two hundred. A path the peer is heard on that never proves itself is dead too, later.
     */
    fun shown(): Shown =
        when {
            failed >= ABANDON_AFTER_FAILURES && pace.questions >= ABANDON_AFTER_QUESTIONS -> Shown.Dead
            failed >= 2 * ABANDON_AFTER_FAILURES -> Shown.Dead
            else -> Shown.Nothing
        }
}

/** What the tries of a path say of it. */
internal enum class Shown { Nothing, Dead }

/**
 * How many validations of one move must fail, the carrying path answering through the last, and how many questions go unanswered, before the
 * move is given up and its socket closed: the old path demonstrably works and the new one demonstrably does not.
 */
private const val ABANDON_AFTER_FAILURES = 3
private const val ABANDON_AFTER_QUESTIONS = 8

/**
 * The timers of one validation of a path: when it is next asked for a fresh PATH_CHALLENGE ([Pace]), and when the validation is
 * abandoned (RFC 9000 §8.2.4) if no PATH_RESPONSE came. Quiche resends a challenge when its loss timer passes it, which a
 * path that carries data keeps pushing back, and can stop asking altogether on a path it already gave up once.
 * A question that could not be answered before the abandonment, one new-path round trip ([newRttNanos]) later, is not
 * asked: the abandonment falls due in its place. One a report has asked is: its answer counts after the abandonment too.
 */
internal class Cadence(
    val pace: Pace,
    val abandonAt: Nanos,
    private val newRttNanos: Long,
) {
    val challengeDue: Nanos =
        when (pace.turn) {
            Asks.Report -> pace.next
            Asks.Timer -> if (pace.next.value + newRttNanos > abandonAt.value) abandonAt else pace.next
        }

    /** The same validation, its path asked at [pace]. */
    fun at(pace: Pace): Cadence = Cadence(pace, abandonAt, newRttNanos)

    /** The same validation, begun at [now], abandoned [limit] later if that is sooner. */
    fun within(
        now: Nanos,
        limit: Span,
    ): Cadence = Cadence(pace, if (now + limit.nanos < abandonAt) now + limit.nanos else abandonAt, newRttNanos)
}

/**
 * The questions quiche has sent on the path being validated, [sent], as far as its statistics tell, and the peer's packets [received] there:
 * those that proved to be the peer's, so nobody else can add one. A path that carries nothing is sent nothing but questions and answers to
 * the peer's own, so its packets are counted less those received: an answer taken for a question would put off the next one just when
 * the path showed that it carries. On the path that carries the connection they are the loss timer's expiries, each of which asks again.
 */
internal class Questions(
    val sent: Long,
    val received: Long,
    private val each: Long = 1L,
) {
    /** With one asked for now, counted once it left. */
    fun withOneMore(): Questions = Questions(sent + each, received, each)

    /** With an answer of ours still to leave for each packet the peer sent [since]: a peer asks on a path it was asked on. */
    fun answering(since: Questions): Questions = Questions(sent + each * (received - since.received), received, each)
}

/** What quiche sent on the path being validated: the one that carries if it is not validated, else those that neither carry nor are. */
internal fun QuicheConnRef.questions(): Questions {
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

/**
 * How long after a question a path is first asked again here: a little past the PTO of a new path, when quiche's own loss timer
 * asks, so that the two do not take turns.
 */
internal const val ASK_AGAIN_NANOS = CHALLENGE_INTERVAL_NANOS + CHALLENGE_INTERVAL_NANOS / 8
