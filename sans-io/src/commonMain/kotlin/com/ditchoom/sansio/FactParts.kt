package com.ditchoom.sansio

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.describe
import com.ditchoom.outcome.render

/**
 * [failure] by what it is. The text a peer sent with a close is a [Foreign], a thrown cause goes through [put] of a
 * `Throwable`; a [Described] one puts its own typed parts, and any other [Failure] is typed values whose `toString`
 * names a path and numbers.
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
                    is PeerReason.Text -> put("reason", Foreign(reason.text))
                }
            }
        failure is Throwable -> put(name, failure as Throwable)
        failure is End.Violated -> put(name, Shown(failure.render()))
        failure is Described -> group(name, Shown(failure::class.simpleName ?: "Failure")) { failure.describe(this) }
        else -> put(name, Shown(typedLine(failure)))
    }
}

/** What a [Failure]'s `toString` says, where it names its path (`Failure/Rejected/...`); a type that does not is printed as its own name. */
private fun typedLine(failure: Failure): String {
    val text = failure.toString()
    return if (text.startsWith("Failure/")) text else failure::class.simpleName ?: "Failure"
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
