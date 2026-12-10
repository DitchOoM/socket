@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.quic.quiche.NetworkErrorDomain
import com.ditchoom.quic.quiche.NetworkRefusal
import com.ditchoom.quic.quiche.NwChange
import com.ditchoom.quic.quiche.core.observe.Published
import com.ditchoom.transport.NetworkAccess
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Where a Network.framework connection is, as its state handler last said. */
internal sealed interface NwState {
    data object Starting : NwState

    data object Ready : NwState

    /** Failed or cancelled, before or after it was ready. */
    class Ended(
        val refusal: NetworkRefusal,
    ) : NwState
}

/** What a connect waiting on the state handler learns from one state change. */
internal sealed interface NwVerdict {
    data object Ready : NwVerdict

    /** Failed, or waiting on a path that cannot be satisfied; [withheld] says whether the user's settings are why. */
    class Refused(
        val refusal: NetworkRefusal,
        val withheld: NwWithheld,
    ) : NwVerdict
}

/** Whether Network.framework found no path because the user withholds a kind of network access from this app. */
internal sealed interface NwWithheld {
    data object None : NwWithheld

    class Access(
        val access: NetworkAccess,
    ) : NwWithheld
}

/** Whether a state change settled the connect: the first ready or refusal does, once. */
internal sealed interface NwSettled {
    class First(
        val verdict: NwVerdict,
    ) : NwSettled

    data object Not : NwSettled
}

/**
 * A Network.framework connection's state, written by its state handler and read by any thread. The handler runs on a
 * concurrent queue, so two changes can arrive at once: the connect is settled by compare-and-set, exactly once.
 */
@Published
internal class NwLife {
    private val state = AtomicReference<NwState>(NwState.Starting)

    fun view(): NwState = state.load()

    /** Records one state change. */
    fun changed(change: NwChange): NwSettled {
        val refusal = NetworkRefusal(domainOf(change.domain), change.code)
        val next =
            when (change.state) {
                NW_READY -> NwState.Ready
                NW_FAILED, NW_CANCELLED -> NwState.Ended(refusal)
                // Waiting on a path that cannot be satisfied (no route of the peer's family), or for a descriptor no
                // descriptor of its own frees: it would wait for ever, or until other code closes one.
                NW_WAITING ->
                    if (change.pathStatus == PATH_UNSATISFIED ||
                        waitsForADescriptor(change)
                    ) {
                        NwState.Ended(refusal)
                    } else {
                        return NwSettled.Not
                    }
                else -> return NwSettled.Not
            }
        while (true) {
            val seen = state.load()
            when (seen) {
                is NwState.Ended -> return NwSettled.Not
                is NwState.Ready ->
                    when (next) {
                        is NwState.Ended -> if (state.compareAndSet(seen, next)) return NwSettled.Not
                        is NwState.Ready, is NwState.Starting -> return NwSettled.Not
                    }
                is NwState.Starting ->
                    if (state.compareAndSet(seen, next)) {
                        return when (next) {
                            is NwState.Ended -> NwSettled.First(NwVerdict.Refused(next.refusal, withheld(change)))
                            is NwState.Ready, is NwState.Starting -> NwSettled.First(NwVerdict.Ready)
                        }
                    }
            }
        }
    }

    /** Our own cancel: the connection is ended for every later send and receive. */
    fun cancelled() {
        state.store(NwState.Ended(NetworkRefusal(NetworkErrorDomain.Unreported, 0)))
    }

    /** A POSIX `EMFILE` or `ENFILE`: the socket under the connection could not be opened. */
    private fun waitsForADescriptor(change: NwChange): Boolean =
        change.domain == DOMAIN_POSIX && (change.code == POSIX_EMFILE || change.code == POSIX_ENFILE)

    /** The user's settings, read off an unsatisfied path: a denied app also has no route, but retrying cannot help it. */
    private fun withheld(change: NwChange): NwWithheld {
        if (change.pathStatus != PATH_UNSATISFIED) return NwWithheld.None
        return when (change.unsatisfied) {
            UNSATISFIED_CELLULAR_DENIED -> NwWithheld.Access(NetworkAccess.CellularData)
            UNSATISFIED_WIFI_DENIED -> NwWithheld.Access(NetworkAccess.WifiData)
            UNSATISFIED_LOCAL_NETWORK_DENIED -> NwWithheld.Access(NetworkAccess.LocalNetwork)
            else -> NwWithheld.None
        }
    }

    private fun domainOf(domain: Int): NetworkErrorDomain =
        when (domain) {
            DOMAIN_POSIX -> NetworkErrorDomain.Posix
            DOMAIN_DNS -> NetworkErrorDomain.Dns
            DOMAIN_TLS -> NetworkErrorDomain.Tls
            DOMAIN_NONE -> NetworkErrorDomain.Unreported
            else -> NetworkErrorDomain.Other
        }

    private companion object {
        const val NW_WAITING = 1
        const val NW_READY = 3
        const val NW_FAILED = 4
        const val NW_CANCELLED = 5
        const val PATH_UNSATISFIED = 2

        // nw_path_unsatisfied_reason_t; 4 (a required VPN is inactive) is a missing route, not a user's setting.
        const val UNSATISFIED_CELLULAR_DENIED = 1
        const val UNSATISFIED_WIFI_DENIED = 2
        const val UNSATISFIED_LOCAL_NETWORK_DENIED = 3
        const val DOMAIN_NONE = 0
        const val DOMAIN_POSIX = 1
        const val DOMAIN_DNS = 2
        const val DOMAIN_TLS = 3
        const val POSIX_EMFILE = 24
        const val POSIX_ENFILE = 23
    }
}
