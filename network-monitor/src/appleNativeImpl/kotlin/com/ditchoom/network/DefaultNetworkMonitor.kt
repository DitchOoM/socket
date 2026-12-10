package com.ditchoom.network

/**
 * Apple actual for [platformNetworkMonitor].
 *
 * [AppleNetworkMonitor] wraps `NWPathMonitor` (event-driven) and is zero-arg
 * constructible, so it is the natural reactive default on every Apple target.
 *
 * Lives in `appleNativeImpl` (not `appleMain`) because it references
 * [AppleNetworkMonitor], which depends on the per-target `NWHelpers` cinterop.
 */
internal actual fun platformNetworkMonitor(): NetworkMonitor = AppleNetworkMonitor()
