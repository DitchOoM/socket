package com.ditchoom.network

/**
 * Android refused a network callback because the app already holds as many as it allows (100, requests and callbacks together).
 * `NetworkMonitor.open()` and `NetworkMonitor.shared()` answer it with a [PollingNetworkMonitor]; only a monitor made by hand
 * throws it.
 */
internal class NetworkCallbackLimitReached(
    cause: RuntimeException,
) : IllegalStateException("", cause) {
    override val message: String
        get() =
            "This app already holds as many network callbacks as Android allows (100). Every monitor that is opened holds one until " +
                "it is closed: share one with NetworkMonitor.shared(), or close those no longer used."
}
