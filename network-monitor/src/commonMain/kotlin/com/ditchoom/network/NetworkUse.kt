package com.ditchoom.network

/** Whether an app may send over a network that is not the default one, as the user and the operator leave it. */
sealed interface NetworkUse {
    /** Nothing speaks against it. A metered network at home is one of these. */
    data object Home : NetworkUse

    /** The network is roaming: allowed by the user, and possibly at another price. */
    data object Roaming : NetworkUse

    /** The user forbids it: Data Saver is on, or the network is blocked for this app. */
    data object Forbidden : NetworkUse
}
