package com.ditchoom.socket.testkit.walk

import com.ditchoom.socket.testkit.trace.TraceEvent

/**
 * A change of a connection's path as the earlier walks' logs name it (`PATH Probing(...)`, `PATH Migrated(...)`,
 * `PATH Failed(...)`), read off the core's own path marks: the core publishes no path state, only the marks in its
 * flight recording, which reach the trace as [TraceEvent.PathState] tokens.
 *
 * | core mark | read as |
 * |---|---|
 * | `Moved` | Probing: a socket on the new address, the path probed |
 * | `Migrated` | Migrated |
 * | `ProbeFailed`, `Abandoned` | Failed, probe unanswered (the precondition of the #447 question) |
 * | `Held`, `Skipped` | Failed, no spare connection id |
 * | `Refused`, `OpenRefused`, `LentRefused`, `NoSecond`, `Unpinnable`, `PinnedRefused`, `Unconfirmed`, `SecondLost` | Failed, named by the mark |
 *
 * Every other token (network changes, id pushes, silence) is [Unrelated] to the ledger. The core has no separate
 * validated mark: a validated path is reported as the move that follows it.
 */
public sealed interface WalkPath {
    public data object Unrelated : WalkPath

    public data object Probing : WalkPath {
        override fun toString(): String = "Probing(mark=Moved)"
    }

    public data object Validated : WalkPath

    public data object Migrated : WalkPath {
        override fun toString(): String = "Migrated(mark=Migrated)"
    }

    public data class Failed(
        public val result: Unmoved,
    ) : WalkPath {
        override fun toString(): String = "Failed(result=${result.leaf})"
    }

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
        public data class Other(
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
                else -> Unrelated
            }
    }
}
