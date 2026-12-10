package com.ditchoom.network

/**
 * JS actual for [platformNetworkMonitor].
 *
 * [JsNetworkMonitor] is reactive in the browser (`online`/`offline` events) and
 * polls `os.networkInterfaces()` under Node.js, and is zero-arg constructible.
 */
internal actual fun platformNetworkMonitor(): NetworkMonitor = JsNetworkMonitor()
