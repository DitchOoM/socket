package com.ditchoom.network

/**
 * Thrown when [AndroidNetworkMonitor] cannot register its `ConnectivityManager.NetworkCallback` because
 * the app lacks `ACCESS_NETWORK_STATE`.
 *
 * `:network-monitor`'s own manifest declares the permission, so manifest merging grants it to every
 * consuming app by default; reaching this means the app explicitly removed it:
 *
 * ```xml
 * <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" tools:node="remove"/>
 * ```
 *
 * This is deliberately loud, unlike the missing-`Context` case (which degrades to
 * [PollingNetworkMonitor], see the Android `NetworkMonitor.open()`). Without the permission the
 * callback is registered-but-never-invoked: [NetworkMonitor.state] would sit at
 * [NetworkState.Unknown] forever while [NetworkMonitor.capability] advertised
 * [MonitorMechanism.PlatformSignalled] and [ReachResolution.RouteAndInternet] — a monitor claiming push
 * and the full ladder while nothing can ever push. And `Unknown` is [isTransient], so a well-behaved
 * consumer would wait for it to resolve, forever. A caller that would rather be late than absent can
 * catch this and use [PollingNetworkMonitor], which reads `java.net.NetworkInterface` and needs no
 * permission.
 *
 * `ACCESS_NETWORK_STATE` is a `normal` permission: it is granted at install time and cannot be revoked
 * at runtime, so this either always throws for a given app or never does.
 */
class NetworkMonitorPermissionException(
    cause: Throwable? = null,
) : IllegalStateException("", cause) {
    override val message: String
        get() =
            "ACCESS_NETWORK_STATE is required to observe network changes. com.ditchoom:network-monitor " +
                "declares it, so this app removed it from the merged manifest. Restore it, or use " +
                "PollingNetworkMonitor(), which needs no permission."
}
