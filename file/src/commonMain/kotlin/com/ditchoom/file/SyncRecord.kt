package com.ditchoom.file

import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlin.concurrent.atomics.AtomicReference

/**
 * Whether a sync of one open file has failed. Once one has, the file answers that failure to every append, write and sync after it:
 * the system may have dropped the pages it could not write and would call the next sync a success.
 *
 * The engines run the syncs of one open file one at a time, so no sync can succeed between another's failure and its record.
 */
internal class SyncRecord {
    private sealed interface State {
        object Sound : State

        class Broken(
            val why: FileFailure.SyncFailed,
        ) : State
    }

    private val state = AtomicReference<State>(State.Sound)

    /** [Outcome.Ok], or the failure of the sync that failed. */
    fun soFar(): Outcome<Unit, FileFailure.SyncFailed> =
        when (val now = state.load()) {
            State.Sound -> Outcome.Ok
            is State.Broken -> Outcome.failed(now.why)
        }

    /**
     * What a sync asked for [asked] that came to [answer], the level it reached, answers its caller: never a level below [asked]. A failure is
     * kept. Neither a closed file nor a volume that keeps less is a failed sync.
     */
    fun settle(
        asked: Durability,
        answer: Outcome<Durability, Failure>,
    ): Outcome<Durability, FileNotSynced> =
        answer.fold({ if (it >= asked) Outcome.ok(it) else Outcome.failed(FileFailure.NotDurable(asked, it)) }, { why ->
            if (why === FileFailure.Closed) return@fold Outcome.failed(FileFailure.Closed)
            state.compareAndSet(State.Sound, State.Broken(FileFailure.SyncFailed(why))).let { }
            soFar().fold({ Outcome.failed(FileFailure.SyncFailed(why)) }, { Outcome.failed(it) })
        })
}

/** This level reached when it is at least [asked], and otherwise the failure that has both. */
internal fun Outcome<Durability, Failure>.atLeast(asked: Durability): Outcome<Durability, Failure> =
    fold({ if (it >= asked) Outcome.ok(it) else Outcome.failed(FileFailure.NotDurable(asked, it)) }, { Outcome.failed(it) })
