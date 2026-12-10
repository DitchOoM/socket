package com.ditchoom.network

/**
 * Linux (Kotlin/Native) actual for [platformNetworkMonitor].
 *
 * [LinuxNetworkMonitor] is event-driven (netlink) and zero-arg constructible.
 */
internal actual fun platformNetworkMonitor(): NetworkMonitor = LinuxNetworkMonitor()
