package com.ditchoom.testsuite.harness

import com.ditchoom.outcome.Value

/**
 * A harness facility a test asked for is not on this runtime, or did not answer.
 *
 * Carries a typed [reason], so a caller (or a failure report) can tell "this harness build predates the facility" from
 * "the sidecar refused the request". The message is derived from it for a human reading a stack trace.
 */
class HarnessUnavailable(
    val reason: Reason,
) : IllegalStateException("") {
    override val message: String get() = reason.describe()

    /** Why the facility is unavailable. */
    sealed interface Reason {
        /** Human-readable rendering, built lazily by the exception's message. */
        fun describe(): String

        /**
         * The controller's `/describe` does not list the `udp-toxi` scenario. Usually a harness image older than
         * the facility, which is why absence is per-scenario: a missing QUIC relay must not make an
         * unrelated UDP suite unavailable too.
         */
        data object UdpToxiNotInManifest : Reason {
            override fun describe() = "ScenarioNotInManifest: udp-toxi has no control plane in the manifest"
        }

        /** The sidecar answered the relay-stats request with HTTP [status], not success. */
        @Value
        class RelayStatsRejected(
            val status: Int,
        ) : Reason {
            override fun describe() = "SidecarRejectedRequest: udp-toxi relay stats returned $status"
        }
    }
}
