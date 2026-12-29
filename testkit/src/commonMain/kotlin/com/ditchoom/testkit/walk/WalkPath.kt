package com.ditchoom.testkit.walk

import com.ditchoom.outcome.Value
import com.ditchoom.trace.TraceEvent

/**
 * A change of a connection's path as a walk's log names it (`PATH Probing(...)`, `PATH Migrated(...)`,
 * `PATH Failed(...)`, `PATH GaveUp(...)`), read off the core's path marks: the core publishes no path state, only the
 * marks in its flight recording, which reach the trace as [TraceEvent.PathState] tokens.
 *
 * | core mark | read as |
 * |---|---|
 * | `Moved` | Probing: a socket on the new address, the path probed |
 * | `Migrated` | Migrated |
 * | `ProbeFailed`, `Abandoned` | Failed, probe unanswered |
 * | `Held`, `Skipped` | Failed, no spare connection id |
 * | `Refused`, `OpenRefused`, `LentRefused`, `NoSecond`, `Unpinnable`, `PinnedRefused`, `Unconfirmed`, `SecondLost` | Failed, named by the mark |
 * | `RebindGaveUp` | GaveUp: the carrying path answered, the move ended where it started |
 * | network changes, id pushes, silence, challenges, the rest of a rebind's marks, a left socket's closing | Unrelated |
 *
 * A token the table does not name is [Unknown], never [Unrelated], so a mark the core adds is seen. The core has no
 * separate validated mark: a validated path is reported as the move that follows it.
 */
public sealed interface WalkPath {
    /** A mark that neither opens nor ends a move. */
    public data object Unrelated : WalkPath

    public data object Probing : WalkPath {
        override fun toString(): String = "Probing(mark=Moved)"
    }

    public data object Validated : WalkPath

    public data object Migrated : WalkPath {
        override fun toString(): String = "Migrated(mark=Migrated)"
    }

    @Value
    public class Failed(
        public val result: Unmoved,
    ) : WalkPath {
        override fun toString(): String = "Failed(result=${result.leaf})"
    }

    /**
     * The move a rebind of a silent path opened was given up: the carrying path answered first, so the connection
     * stays where it was and nothing failed.
     */
    public data object GaveUp : WalkPath {
        override fun toString(): String = "GaveUp(mark=RebindGaveUp)"
    }

    /** A mark this reading does not name: the core's vocabulary grew past it. */
    @Value
    public class Unknown(
        public val token: String,
    ) : WalkPath

    public sealed interface Unmoved {
        public val leaf: String

        /** The probe went unanswered. */
        public data object PathNotValidated : Unmoved {
            override val leaf: String = "PathNotValidated"
        }

        /** The move waited for, or let pass, a spare connection id the peer had not given. */
        public data object NoSpareConnectionId : Unmoved {
            override val leaf: String = "NoSpareConnectionId"
        }

        /** Any other refusal, named by its mark. */
        @Value
        public class Other(
            override val leaf: String,
        ) : Unmoved
    }

    public companion object {
        public fun of(event: TraceEvent.PathState): WalkPath =
            when (val token = event.phase) {
                "Moved" -> Probing
                "Migrated" -> Migrated
                "ProbeFailed", "Abandoned" -> Failed(Unmoved.PathNotValidated)
                "Held", "Skipped" -> Failed(Unmoved.NoSpareConnectionId)
                "Refused", "OpenRefused", "LentRefused", "NoSecond", "Unpinnable", "PinnedRefused", "Unconfirmed", "SecondLost" ->
                    Failed(Unmoved.Other(token))
                "RebindGaveUp" -> GaveUp
                // The network monitor's news, and the loss of the socket it often comes with.
                "Usable", "Rehomed", "Gone", "PinnedLost", "News", "SocketLost",
                // Marks of a path or a move that neither open nor end one.
                "Unpinned", "Reprobed", "Challenged", "PushedOut", "PushAtCapacity", "PushRefused",
                "Silent", "Answering", "Pinged", "Rebind", "RebindStale", "RebindServed", "RebindHeld", "RebindForbidden",
                "LeftClosedSocketFailed", "LeftClosedFurtherMove", "LeftClosedMoveGivenUp", "ReopenKept", "KeptBeside",
                -> Unrelated
                else -> Unknown(token)
            }
    }
}
