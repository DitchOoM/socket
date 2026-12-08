@file:JvmName("JvmNetworkMonitorSelectorKt")
@file:Suppress("unused") // Loaded at runtime via multi-release JAR (META-INF/versions/21)

package com.ditchoom.network

/**
 * JDK 21+ network-monitor selector (shadows the `jvmMain` version via the
 * multi-release JAR). Picks a reactive FFM routing-socket monitor by host OS:
 *
 * - **Linux**: [NetlinkNetworkMonitor] (`AF_NETLINK` route socket).
 * - **macOS**: [RouteNetworkMonitor] (`PF_ROUTE` route socket).
 * - **Windows / other**: [PollingNetworkMonitor] — no reactive routing socket is
 *   wired yet (a `NotifyAddrChange` seam can replace it later).
 *
 * Public because the owning platform module (`com.ditchoom:socket`) delegates its
 * JVM platform-monitor actual (behind `NetworkMonitor.open()`) here across the module boundary.
 */
fun defaultJvmNetworkMonitor(): NetworkMonitor {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return when {
        os.contains("linux") -> NetlinkNetworkMonitor()
        os.contains("mac") || os.contains("darwin") -> RouteNetworkMonitor()
        else -> PollingNetworkMonitor()
    }
}
