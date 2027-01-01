package com.ditchoom.network

/** Creates an Apple [NetworkMonitor] backed by `NWPathMonitor`. */
expect fun NetworkMonitor.Companion.apple(): NetworkMonitor
