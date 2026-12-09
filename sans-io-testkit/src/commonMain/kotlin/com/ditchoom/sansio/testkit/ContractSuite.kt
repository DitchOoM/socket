package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.BusyKind
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Feature
import com.ditchoom.outcome.FrameKind
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.LimitExceeded
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.NotNegotiated
import com.ditchoom.outcome.Rejected
import com.ditchoom.outcome.Unavailable
import com.ditchoom.sansio.Machine
import kotlin.test.Test

/**
 * The executable spec of the sans-io contract. Every machine's tests subclass it and inherit one test per rule it can
 * check for any machine; a machine of an older release must keep passing the suite of every later one.
 *
 * - Inbound is read-forward: the [transcript] fed whole, split at every byte offset, and one byte at a time gives the
 *   same events and the same output ([ContractRule.SplitChangedResult]). The harness meanwhile checks that unread bytes
 *   are offered again, that `Want.atLeast` is honoured and never spins, and that nothing is read past what was offered.
 * - Nothing readable waits for new bytes: after every piece of the transcript, at every split, offering what is unread
 *   again reads none of it ([ContractRule.Stalled]); a wait that ends with bytes unread answers `Next.Reoffer`.
 * - Output has one path: with no room nothing is written and nothing is lost; room granted a byte more at a time gives
 *   the same output as ample room ([ContractRule.ZeroRoomChangedResult]).
 * - The stream finishing at every offset gives a typed end: `End.PeerFinished` at a frame boundary,
 *   `End.Truncated` otherwise, whose `receivedBytes` counts from the last boundary and is less than `expectedBytes`
 *   ([ContractRule.UntypedEnd]); lost at every offset, `End.Lost`, reported once.
 * - A frame larger than the limit is refused from its header, before any of its body is held
 *   ([ContractRule.NotRefusedFromHeader]).
 * - The leak gate: every kept slice is released by the end of every run ([ContractRule.Leaked]).
 * - Every failure the protocol can produce is in exactly one of `Unavailable`, `Rejected`, `End`
 *   ([ContractRule.FailureNotInOneGroup]); the compiler cannot stop a class implementing two. A kind
 *   it names is one of outcome's, or carries the protocol's prefix above 0xFFFF ([ContractRule.FailureKindUnowned]).
 *
 * The checks run under JUnit 4 and JUnit 5 (Jupiter) alike: each carries both frameworks' test annotation, and the
 * kit brings neither framework, so a consumer's own test runtime decides. A runtime with both engines (Jupiter plus
 * Vintage) runs them twice.
 */
public abstract class ContractSuite {
    /** A fresh machine that reports what it decodes, and the end it sees, to [log]. */
    public abstract fun machine(log: EventLog): Machine

    /** Well-formed inbound bytes, position to limit: several frames, ending at a frame boundary. Never consumed. */
    public abstract val transcript: ReadBuffer

    /**
     * The offsets in [transcript] (from its position) where a frame ends, ascending, the last one its size. Declared,
     * not inferred: a machine that called a cut frame an orderly end would otherwise make its own boundaries.
     */
    public abstract val frameEnds: IntArray

    /**
     * One of each failure leaf the protocol can produce (its own sealed failure type, and any shared failure it hands
     * out such as `LimitExceeded`), or [Failures.None] for a protocol that produces none: declared either way, so the
     * check below is never passed by leaving it out.
     */
    public abstract val failures: Failures

    /** Only the header, position to limit, of a frame larger than the machine's limit. Never consumed. */
    public abstract val oversizedHeader: ReadBuffer

    /** The harness each run drives [machine] with. */
    public open fun harness(machine: Machine): MachineHarness = MachineHarness(machine)

    @Test
    @JupiterTest
    public fun inboundIsReadForwardAtEverySplit() {
        val size = transcript.remaining()
        val whole = run(intArrayOf(size))
        for (k in 1 until size) {
            same(ContractRule.SplitChangedResult, "split at offset $k of $size", whole, run(intArrayOf(k, size)))
        }
    }

    @Test
    @JupiterTest
    public fun inboundIsReadForwardByteByByte() {
        val size = transcript.remaining()
        same(ContractRule.SplitChangedResult, "fed one byte at a time", run(intArrayOf(size)), run(IntArray(size) { it + 1 }))
    }

    @Test
    @JupiterTest
    public fun nothingReadableWaitsForNewBytes() {
        val size = transcript.remaining()
        for (k in 1..size) {
            val log = EventLog()
            val h = harness(machine(log))
            h.room(Int.MAX_VALUE)
            for ((from, to) in arrayOf(0 to k, k to size)) {
                feedRange(h, from, to)
                if (h.readsWhenOfferedAgain()) {
                    violation(
                        ContractRule.Stalled,
                        "split at offset $k of $size: after bytes [$from, $to) the machine read unread bytes when they " +
                            "were offered again, so it waited on bytes it had (answer Next.Reoffer once it can read them)",
                    )
                }
            }
            if (!h.isEnded) h.lose()
            h.assertNothingKept()
        }
    }

    @Test
    @JupiterTest
    public fun theOpeningSurvivesNoRoom() {
        val ample = opening(harness(machine(EventLog())))
        val h = harness(machine(EventLog()))
        h.room(0)
        val starved = h.writtenHex()
        if (starved.isNotEmpty()) violation(ContractRule.ZeroRoomChangedResult, "opened with no room and wrote \"$starved\"")
        val got = StringBuilder()
        var room = 0
        while (got.length < ample.length && room <= ample.length + 1) {
            h.room(++room)
            got.append(h.writtenHex())
        }
        same(ContractRule.ZeroRoomChangedResult, "the opening, room granted one byte more at a time", ample, got.toString())
        h.lose()
        h.assertNothingKept()
    }

    /**
     * Room runs out after the opening: what this side says first (an MQTT CONNECT, a WebSocket upgrade request) goes out
     * with room, as on a real link, where the peer answers only what it was sent; a protocol whose peer speaks first has
     * an empty opening. [theOpeningSurvivesNoRoom] covers the opening itself.
     */
    @Test
    @JupiterTest
    public fun noRoomWritesNothingAndLosesNothing() {
        val size = transcript.remaining()
        val ample = output(size, Int.MAX_VALUE)
        val log = EventLog()
        val h = harness(machine(log))
        opening(h)
        h.room(0)
        feedRange(h, 0, size)
        val starved = h.writtenHex()
        if (starved.isNotEmpty()) violation(ContractRule.ZeroRoomChangedResult, "wrote \"$starved\" with no room")
        h.room(Int.MAX_VALUE)
        same(ContractRule.ZeroRoomChangedResult, "room granted after the input", ample, h.writtenHex())
        h.lose()
        h.assertNothingKept()
    }

    @Test
    @JupiterTest
    public fun outputIsTheSameWhateverTheRoom() {
        val size = transcript.remaining()
        val ample = output(size, Int.MAX_VALUE)
        val log = EventLog()
        val h = harness(machine(log))
        opening(h)
        h.room(0)
        feedRange(h, 0, size)
        val got = StringBuilder()
        var room = 0
        while (got.length < ample.length && room <= ample.length + 1) {
            h.room(++room)
            got.append(h.writtenHex())
        }
        same(ContractRule.ZeroRoomChangedResult, "room granted one byte more at a time", ample, got.toString())
        h.lose()
        h.assertNothingKept()
    }

    @Test
    @JupiterTest
    public fun theStreamFinishingAtEveryOffsetGivesATypedEnd() {
        val size = transcript.remaining()
        val ends = frameEnds
        for (k in 0..size) {
            val log = EventLog()
            val h = harness(machine(log))
            h.room(Int.MAX_VALUE)
            feedRange(h, 0, k)
            if (!h.isEnded) h.finish()
            if (!h.isEnded) h.end(End.PeerFinished)
            h.assertNothingKept()
            if (log.endCount != 1) violation(ContractRule.UntypedEnd, "finished at offset $k: ${log.endCount} ends reported")
            val end = log.lastEnd
            var frameStart = 0
            for (e in ends) if (e <= k) frameStart = e
            if (frameStart == k) {
                if (end != End.PeerFinished) {
                    violation(
                        ContractRule.UntypedEnd,
                        "finished at boundary $k: $end, not End.PeerFinished",
                    )
                }
            } else {
                val typed =
                    end is End.Truncated &&
                        end.receivedBytes == (k - frameStart).toLong() &&
                        end.expectedBytes > end.receivedBytes
                if (!typed) {
                    violation(
                        ContractRule.UntypedEnd,
                        "finished at offset $k, ${k - frameStart} bytes into the frame at $frameStart: $end, " +
                            "not End.Truncated with received=${k - frameStart}, expected > received",
                    )
                }
            }
        }
    }

    @Test
    @JupiterTest
    public fun theLinkLostAtEveryOffsetEndsOnceAsLost() {
        val size = transcript.remaining()
        for (k in 0..size) {
            val log = EventLog()
            val h = harness(machine(log))
            h.room(Int.MAX_VALUE)
            feedRange(h, 0, k)
            h.lose()
            h.lose()
            h.assertNothingKept()
            if (log.endCount != 1 || log.lastEnd !is End.Lost) {
                violation(
                    ContractRule.UntypedEnd,
                    "lost at offset $k: ${log.endCount} ends, last ${if (log.endCount > 0) log.lastEnd else "none"}",
                )
            }
        }
    }

    @Test
    @JupiterTest
    public fun aFrameLargerThanTheLimitIsRefusedFromItsHeader() {
        val header = oversizedHeader.slice()
        val length = header.remaining()
        val log = EventLog()
        val h = harness(machine(log))
        h.room(Int.MAX_VALUE)
        val start = header.position()
        for (i in 0 until length) {
            if (h.isEnded) break
            header.setLimit(start + i + 1)
            header.position(start + i)
            h.feed(header)
        }
        if (!h.hasRefused) {
            violation(
                ContractRule.NotRefusedFromHeader,
                "a $length-byte oversized header fed, the machine still reads (last ${h.lastWant}, ${h.lastNext})",
            )
        }
        if (h.heldHighWater > length) {
            violation(ContractRule.NotRefusedFromHeader, "held ${h.heldHighWater} bytes for a $length-byte header")
        }
        if (!h.isEnded) h.lose()
        h.assertNothingKept()
    }

    @Test
    @JupiterTest
    public fun everyFailureIsInExactlyOneGroup() {
        for (f in failures.all) {
            val groups =
                (if (f is Unavailable) 1 else 0) + (if (f is Rejected) 1 else 0) + (if (f is End) 1 else 0)
            if (groups != 1) {
                violation(ContractRule.FailureNotInOneGroup, "$f (${f::class.simpleName}) is in $groups of Unavailable, Rejected, End")
            }
        }
    }

    @Test
    @JupiterTest
    public fun everyFailureKindIsOutcomesOrCarriesTheProtocolsPrefix() {
        for (f in failures.all) {
            val (id, owned) = kindOf(f)
            if (!owned) {
                violation(
                    ContractRule.FailureKindUnowned,
                    "$f (${f::class.simpleName}) has kind id $id: ids up to 0xFFFF are outcome's own kinds; a protocol's carry its prefix above",
                )
            }
        }
    }

    /** Feeds the transcript cut at [cuts] (piece ends, ascending, the last its size) with ample room, then finishes. */
    private fun run(cuts: IntArray): String {
        val log = EventLog()
        val h = harness(machine(log))
        h.room(Int.MAX_VALUE)
        var from = 0
        for (to in cuts) {
            feedRange(h, from, to)
            from = to
        }
        val output = h.writtenHex()
        if (!h.isEnded) h.finish()
        if (!h.isEnded) h.end(End.PeerFinished)
        h.assertNothingKept()
        return "events: ${log.transcript()}\noutput: $output${h.writtenHex()}"
    }

    /** What [h]'s machine writes on opening, with ample room. Leaves the room ample. */
    private fun opening(h: MachineHarness): String {
        h.room(Int.MAX_VALUE)
        return h.writtenHex()
    }

    /** The output, after the opening, of feeding the first [size] transcript bytes whole under [room]. */
    private fun output(
        size: Int,
        room: Int,
    ): String {
        val h = harness(machine(EventLog()))
        opening(h)
        h.room(room)
        feedRange(h, 0, size)
        val out = h.writtenHex()
        h.lose()
        return out
    }

    private fun feedRange(
        h: MachineHarness,
        from: Int,
        to: Int,
    ) {
        if (from == to || h.isEnded) return
        val t = transcript.slice()
        t.setLimit(to)
        t.position(from)
        h.feed(t)
    }

    private fun same(
        rule: ContractRule,
        how: String,
        expected: String,
        actual: String,
    ) {
        if (expected != actual) violation(rule, "$how:\nexpected $expected\nactual   $actual")
    }

    private fun violation(
        rule: ContractRule,
        detail: String,
    ): Nothing = throw ContractViolation(rule, detail)

    /** The id of the open kind [f] names (0 for none), and whether outcome declares it or it carries a protocol's prefix. */
    private fun kindOf(f: Failure): Pair<Int, Boolean> =
        when (f) {
            is Busy -> owned(f.what.id, f.what in BusyKinds)
            is LimitExceeded -> owned(f.which.id, f.which in Limits)
            is NotNegotiated -> owned(f.feature.id, f.feature in Features)
            is End.Lost -> owned(f.why.id, f.why in LossKinds)
            is End.Overrun -> owned(f.which.id, f.which in Limits)
            is End.Truncated -> owned(f.at.id, f.at == FrameKind.None)
            is End.Violated -> owned(f.at.id, f.at == FrameKind.None)
            else -> owned(0, true)
        }

    private fun owned(
        id: Int,
        known: Boolean,
    ): Pair<Int, Boolean> = id to (known || id > OUTCOME_KINDS)

    private companion object {
        const val OUTCOME_KINDS = 0xFFFF
        val BusyKinds = setOf(BusyKind.Queue, BusyKind.FlowWindow, BusyKind.Sender, BusyKind.PacketIds)
        val Limits = setOf(Limit.MessageBytes, Limit.HeldBytes, Limit.HeldMessages, Limit.InFlightOps, Limit.QueuedSendBytes)
        val Features = setOf(Feature.QuicDatagrams, Feature.WebSocketExtension, Feature.ServerPush)
        val LossKinds =
            setOf(
                LossKind.IdleTimeout,
                LossKind.KeepAliveUnanswered,
                LossKind.NetworkGone,
                LossKind.StatelessReset,
                LossKind.Other,
                LossKind.MessageBoundary,
                LossKind.EndUnconfirmed,
                LossKind.HandshakeUnanswered,
            )
    }
}

/**
 * The failure leaves a protocol declares to [ContractSuite]: one of each, or [None]. A value, so a suite declares its
 * failures on purpose and an empty list cannot pass the checks by accident.
 */
public class Failures private constructor(
    internal val all: List<Failure>,
) {
    override fun toString(): String = if (all.isEmpty()) "Failures.None" else "Failures(${all.joinToString()})"

    public companion object {
        /** The protocol produces no failure of its own and hands out none of the shared ones. */
        public val None: Failures = Failures(emptyList())

        /** [first] and each of [more]: one of each leaf the protocol can produce. */
        public fun of(
            first: Failure,
            vararg more: Failure,
        ): Failures = Failures(listOf(first) + more)
    }
}
