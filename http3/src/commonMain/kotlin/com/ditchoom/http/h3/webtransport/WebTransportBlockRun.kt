package com.ditchoom.http.h3.webtransport

import kotlinx.coroutines.CancellationException

/**
 * What a session's block came to, written once by the block's own coroutine and read once the session's run has joined
 * it: what it returned, or what it threw.
 */
internal class WebTransportBlockRun<R> {
    private var outcome: Outcome = Outcome.NotRun

    private sealed interface Outcome {
        data object NotRun : Outcome

        class Returned(
            val value: Any?,
        ) : Outcome

        class Threw(
            val thrown: Throwable,
        ) : Outcome
    }

    /** Runs [block], keeping what it returned or threw; a throw goes on to the session's run, which ends the session for it. */
    suspend fun run(block: suspend () -> R) {
        try {
            outcome = Outcome.Returned(block())
        } catch (cancelled: CancellationException) {
            outcome = Outcome.Threw(cancelled)
            throw cancelled
        } catch (thrown: Throwable) {
            outcome = Outcome.Threw(thrown)
            throw thrown
        }
    }

    /** [returned] of the block's value; what the block threw is rethrown here, to the caller of the block form. */
    fun <X> after(returned: (R) -> X): X =
        when (val now = outcome) {
            is Outcome.Returned -> {
                @Suppress("UNCHECKED_CAST")
                returned(now.value as R)
            }
            is Outcome.Threw -> throw now.thrown
            Outcome.NotRun -> error("a session's run returns only after its block") // unreachable: run joins the block
        }
}
