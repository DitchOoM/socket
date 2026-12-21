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

/** [reason] is an `nw_path_unsatisfied_reason_t`; 4 (a required VPN is inactive) is a missing route. */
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

/**
 * What is known of the interface a failed connect's route leaves through. [Restricted] is the evidence XNU's `inp_restricted_send`
 * gives (the `SO_FILT_HINT_IFDENIED` socket event): the interface is one this socket may not use (cellular, expensive or constrained).
 * An EHOSTUNREACH alone cannot say so, so nothing is [Restricted] without that evidence.
 */
internal sealed interface InterfaceUse {
    data object Unrestricted : InterfaceUse

    data object Restricted : InterfaceUse
}
