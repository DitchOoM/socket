package com.ditchoom.file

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
    fun soFar(): Outcome<Unit> =
        when (val now = state.load()) {
            State.Sound -> Outcome.Ok
            is State.Broken -> Outcome.failed(now.why)
        }

    /** What a sync that answered [answer], the level it reached, answers its caller; a failure is kept. A closed file is not a failed sync. */
    fun settle(answer: Outcome<Durability>): Outcome<Durability> =
        answer.fold({ Outcome.ok(it) }, { why ->
            if (why === FileFailure.Closed) return@fold Outcome.failed(why)
            state.compareAndSet(State.Sound, State.Broken(FileFailure.SyncFailed(why)))
            soFar().fold({ answer }, { Outcome.failed(it) })
        })
}

/**
 * Ok when the sync reached at least [asked], and otherwise the failure that says the volume does not keep it: for a call whose own
 * answer has no room for the level reached, so a weaker one is never taken for the one asked for.
 */
@PublishedApi
internal fun Outcome<Durability>.atLeast(asked: Durability): Outcome<Unit> =
    fold({ if (it >= asked) Outcome.Ok else Outcome.failed(FileFailure.Unsupported(FileFeature.DurableSync)) }, { Outcome.failed(it) })
