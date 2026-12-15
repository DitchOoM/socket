package com.ditchoom.sansio

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.describe
import com.ditchoom.outcome.render

/**
 * [failure] by what it is. The text a peer sent with a close is its size, a thrown cause is its type ([put] of a
 * `Throwable`); every other [Failure] is typed values whose `toString` names a path and numbers.
 */
@ExperimentalSansIoApi
public fun FactWriter.put(
    name: String,
    failure: Failure,
) {
    when {
        failure is End.Threw -> group(name, Shown("Threw")) { put("cause", failure.cause) }
        failure is End.PeerClosed ->
            group(name, Shown("PeerClosed")) {
                put("code", Shown(failure.code.describe()))
                when (val reason = failure.reason) {
                    is PeerReason.None -> Unit
                    is PeerReason.Text -> put("reason", Sized(utf8Size(reason.text)))
                }
            }
        failure is Throwable -> put(name, failure as Throwable)
        failure is End.Violated -> put(name, Shown(failure.render()))
        else -> put(name, Shown(failure.toString()))
    }
}

/** [state] by its case and what the case holds. */
@ExperimentalSansIoApi
public fun FactWriter.put(
    name: String,
    state: SessionState,
) {
    when (state) {
        is SessionState.Idle -> put(name, Shown("Idle"))
        is SessionState.Connecting -> group(name, Shown("Connecting")) { put("attempt", state.attempt) }
        is SessionState.Live -> group(name, Shown("Live")) { put("rung", Shown(state.rung.text)) }
        is SessionState.Waiting ->
            group(name, Shown("Waiting")) {
                put("retryIn", state.retryIn)
                put("last", state.last)
            }
        is SessionState.Closing -> group(name, Shown("Closing")) { put("within", state.within) }
        is SessionState.Closed -> group(name, Shown("Closed")) { put("last", state.last) }
    }
}
