package com.ditchoom.io.testkit.wait

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.Value

/**
 * What a protocol's documentation says ends a wait. A wait starts at the call that asks and ends at its deadline; the one question is
 * whether the pieces that arrive meanwhile start it again.
 */
@ExperimentalIoApi
public sealed interface WaitRule {
    /** The deadline is counted once, from the call, and what arrives meanwhile (a part of the answer included) does not move it. */
    public data object OneEndInAll : WaitRule

    /** The deadline is counted again from the last arrival that is one of [counts]; any other arrival leaves it. */
    @Value
    public class SinceProgress(
        public val counts: Set<Progress>,
    ) : WaitRule {
        init {
            require(counts.isNotEmpty()) { "a rule that counts nothing as progress is OneEndInAll" }
        }
    }
}

/** What an arrival can be that moves a deadline, in the order of how much of it a peer must send to do it. */
@ExperimentalIoApi
public enum class Progress {
    /** Any byte, a part of a frame, a message or a head included. */
    AnyByte,

    /** A whole piece of the protocol, even one that carries nothing (an empty frame, a ping, a keep-alive, an interim head). */
    WholePiece,

    /** Bytes of what the read is for. */
    Content,
}

/**
 * Whom a byte that is due in the very instant its deadline passes belongs to. A row of the table, not a rule to keep: which of the two
 * comes first is the order two timers of one instant are served in, and what must hold either way is that the byte is not lost.
 */
@ExperimentalIoApi
public enum class Tie {
    /** The byte is taken, then the deadline is looked at: a read that finds the byte there answers it. */
    BytesFirst,

    /** The deadline is looked at first. */
    DeadlineFirst,
}

/** Where a protocol says what its wait is, and in whose words. */
@ExperimentalIoApi
public sealed interface Documented {
    /** The rule is written at [where] (a type, a property or a document), and [quote] is its text. */
    @Value
    public class Stated(
        public val where: String,
        public val quote: String,
    ) : Documented

    /** Nothing at [where] says how the wait is counted: [why] it is pinned as it is. A row, not a pass. */
    @Value
    public class NotStated(
        public val where: String,
        public val why: String,
    ) : Documented
}

/** The words by which a quote can be said to state [rule]: at least one of them is in a statement of it. */
@ExperimentalIoApi
internal fun WaitRule.vocabulary(): List<String> =
    when (this) {
        WaitRule.OneEndInAll -> listOf("in all", "one wait", "one end", "from the call", "from its first", "whole wait", "all told")
        is WaitRule.SinceProgress ->
            listOf(
                "without a byte",
                "since the last",
                "from the last",
                "between",
                "after the last",
                "gap",
                "again",
                "next piece",
                "next byte",
            )
    }

/**
 * What a peer must send, every deadline, to keep a read waiting for ever under this rule: the open end of a rule that counts progress. A rule
 * that counts what the read is for ([Progress.Content]) is the slow sender's, who is wanted; the others can be had by a peer that sends nothing of
 * use.
 */
@ExperimentalIoApi
internal fun WaitRule.heldOpenBy(): String =
    when (this) {
        WaitRule.OneEndInAll -> "nothing: one end in all"
        is WaitRule.SinceProgress ->
            when {
                Progress.AnyByte in counts -> "one byte of anything each deadline"
                Progress.WholePiece in counts -> "one piece that carries nothing each deadline"
                else -> "one byte of content each deadline (a slow sender, not a trick)"
            }
    }
