package com.ditchoom.testkit

import com.ditchoom.network.InternalNetworkApi
import com.ditchoom.network.NetworkMonitor

/**
 * Makes this process one that installed no network monitor: undoes [NetworkMonitor.Companion.installProcessDefault], so that a test sees what an
 * app sees that never installed one, whatever an earlier test did. Does not close the monitor it drops.
 */
@OptIn(InternalNetworkApi::class)
fun forgetInstalledNetworkMonitor() = NetworkMonitor.forgetProcessDefault()
