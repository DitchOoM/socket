package com.ditchoom.network

/**
 * wasmJs actual for [platformNetworkInterfaces]. A browser page has no network-interface list, so
 * this is always empty (matching the JS-in-a-browser branch).
 */
internal actual fun platformNetworkInterfaces(): List<NetworkInterfaceInfo> = emptyList()
