package com.ditchoom.testkit

import com.ditchoom.network.InternalNetworkApi
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.forgetAndroidApplicationContext

/** Makes this process one where nothing captured an application context, as when App Startup is off: for a test of what an app then gets. */
@OptIn(InternalNetworkApi::class)
fun forgetAndroidContext() = NetworkMonitor.forgetAndroidApplicationContext()
