package com.ditchoom.io.testkit.wait

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.Value
import kotlinx.coroutines.test.TestScope
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * One protocol's read, described for [WaitSuite]. The description is data: the protocol says what its wait is documented to be, what its
 * bytes look like and how to open one read over a peer that plays a [PeerScript]; the suite plays every scenario against it.
 */
@ExperimentalIoApi
public interface WaitSubject {
    /** What the row is called, side included: "HTTP/1.1 server, request content". */
    public val name: String

    /** The rule the protocol documents. */
    public val rule: WaitRule

    /** Where it documents it. */
    public val documented: Documented

    public val wire: WaitWire

    /**
     * Whether the wait stops while our own side reads nothing (every receive chunk held), and the suite plays [WaitScenario.OurSideStops].
     * Without a default on purpose: a protocol that adds a wait to the kit says what it does when this side is the slow one.
     */
    public val readsStop: ReadsStop

    public val tie: Tie get() = Tie.BytesFirst

    /** Whether the wait is a call's own ([Reads.Many]) or a setting of a connection that one read plays to its end ([Reads.OnePerConnection]). */
    public val reads: Reads get() = Reads.Many

    /**
     * The deadline the scenarios are played with: any, for a wait that a caller or a setting names; for one that is fixed (a constant of the
     * protocol's) that one, which [WaitReader.read] is given and has nothing to do with. At least four seconds, or a scenario's own times pass it.
     */
    public val deadline: Duration get() = 10.seconds

    /** Scenarios that this read cannot be asked, by why (a wait that is a setting of the connection is asked once). */
    public val notApplicable: Map<WaitScenario, String> get() = emptyMap()

    /**
     * Scenarios in which the protocol does not do what [rule] says today: what it does instead, pinned, and why. The suite fails when the
     * behaviour changes, in either direction, so a pin is removed in the commit that cures it.
     */
    public val deviations: Map<WaitScenario, Deviation> get() = emptyMap()

    /**
     * A fresh read over a fresh peer that plays [script]: the peer's time is the time of this scope's scheduler, and what the read waits with
     * must follow that scheduler too (a clock of the connection's, set from [TestScope.testScheduler]).
     */
    public fun TestScope.open(script: PeerScript): WaitReader
}

/** How many reads a [WaitReader] answers over one peer. */
@ExperimentalIoApi
public enum class Reads {
    /** A read is asked again and again over the same peer: the deadline is the call's. */
    Many,

    /** The wait is set when the connection is made, or fixed, and one read is the connection played to its end. */
    OnePerConnection,
}

/** One read at a time of whatever the protocol's read is. */
@ExperimentalIoApi
public fun interface WaitReader {
    /**
     * Waits for the answer, at most [deadline] (a zero one takes only what is there already). Bytes it took and could not use are kept for the
     * next read, also when this one is cancelled or its deadline passes.
     */
    public suspend fun read(deadline: Duration): WaitAnswer
}

/** What a read came to. */
@ExperimentalIoApi
public sealed interface WaitAnswer {
    /** The answer, as the protocol's content bytes. */
    @Value
    public class Answered(
        public val content: List<Int>,
    ) : WaitAnswer

    /** The deadline passed, and the read can be asked again. */
    public data object Passed : WaitAnswer

    /** The stream or the connection ended, or the protocol closed it ([how]). */
    @Value
    public class Ended(
        public val how: String,
    ) : WaitAnswer
}

/** What one read of a scenario came to, and when (from the scenario's start, on the hand clock). */
@ExperimentalIoApi
@Value
public class Observation internal constructor(
    val kind: Kind,
    val at: Duration,
) {
    public enum class Kind { Answered, Passed, Ended, WrongContent }

    override fun toString(): String = "$kind@$at"
}

/** What a protocol does instead of its rule, in one scenario. */
@ExperimentalIoApi
public class Deviation(
    /** Why: one sentence, written for a reader of the repository. */
    public val reason: String,
    /** What each read of the scenario comes to. */
    public val trace: List<Observation>,
)

/** The scenarios of the suite. */
@ExperimentalIoApi
public sealed interface WaitScenario {
    /** The peer sends nothing. */
    public data object Silence : WaitScenario

    /** The answer, a byte at a time, each just before the deadline would pass. */
    public data object DripJustBefore : WaitScenario

    /** Pieces that carry nothing, each just before the deadline would pass. */
    @Value
    public class NothingJustBefore(
        val piece: String,
    ) : WaitScenario

    /** The answer, whole but for its last byte. */
    public data object WholeButLast : WaitScenario

    /** The answer, whole, and then the next read: the end of what follows never comes. */
    public data object TheEndNeverComes : WaitScenario

    /** What is there already is taken with a zero deadline; nothing there is not waited for. */
    public data object AlreadyThere : WaitScenario

    /** A read is cancelled with a part of the answer held, and the next read gets it. */
    public data object CancelledKeepsWhatCame : WaitScenario

    /** A read's deadline passes with a part of the answer held, the rest comes later, and the second read gets it whole. */
    public data object DeadlineKeepsWhatCame : WaitScenario

    /** The last byte is due in the instant the deadline passes. */
    public data object SameTurn : WaitScenario

    /**
     * Our own side stops reading for longer than the wait and goes on: nothing is ended, and the wait has what it had left. Then the
     * peer is silent for good, and the wait ends the stopped time later than it would have.
     */
    public data object OurSideStops : WaitScenario

    /** The documentation says how the wait is counted. */
    public data object DocumentedRule : WaitScenario
}
