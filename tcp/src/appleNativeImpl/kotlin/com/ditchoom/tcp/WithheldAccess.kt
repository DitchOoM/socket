package com.ditchoom.tcp

import com.ditchoom.address.Dialed
import com.ditchoom.transport.NetworkAccess
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure

/** Whether Network.framework finds no path because the user withholds a kind of access from this app. */
internal sealed interface WithheldAccess {
    /** The path is satisfied, or unsatisfied for a reason that is not a user's setting. */
    data object None : WithheldAccess

    data class Known(
        val access: NetworkAccess,
    ) : WithheldAccess {
        fun connectFailure(dialed: Dialed): TransportException = TransportException(TransportFailure.Connect.AccessDenied(dialed, access))
    }
}

/**
 * [reason] is an `nw_path_unsatisfied_reason_t` (Network.framework path.h): 1 `cellular_denied` ("The user has disabled cellular"),
 * 2 `wifi_denied`, 3 `local_network_denied`; 0 `not_available` ("No reason is given") and 4 `vpn_inactive` are no user's refusal.
 * No reason names [NetworkAccess.InterfaceRestricted]: the shim sets no prohibit-expensive or prohibit-constrained on its
 * connections, and a denied interface is already the more specific [NetworkAccess.CellularData] or [NetworkAccess.WifiData].
 */
internal fun withheldAccess(reason: Int): WithheldAccess =
    when (reason) {
        NW_UNSATISFIED_CELLULAR_DENIED -> WithheldAccess.Known(NetworkAccess.CellularData)
        NW_UNSATISFIED_WIFI_DENIED -> WithheldAccess.Known(NetworkAccess.WifiData)
        NW_UNSATISFIED_LOCAL_NETWORK_DENIED -> WithheldAccess.Known(NetworkAccess.LocalNetwork)
        else -> WithheldAccess.None
    }

internal const val NW_UNSATISFIED_CELLULAR_DENIED = 1
internal const val NW_UNSATISFIED_WIFI_DENIED = 2
internal const val NW_UNSATISFIED_LOCAL_NETWORK_DENIED = 3
