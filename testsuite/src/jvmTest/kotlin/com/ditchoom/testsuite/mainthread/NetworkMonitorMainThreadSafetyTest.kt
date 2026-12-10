package com.ditchoom.testsuite.mainthread

import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.listNetworkInterfaces
import com.ditchoom.network.open
import com.ditchoom.network.shared
import kotlin.test.Test
import kotlin.test.assertSame

/*
 * The network-monitor entry points from the main-like thread, each class in a fresh JVM so it is the
 * first use of what it drives (the JDK 21+ desktop monitor's FFM routing socket and libc lookup, the
 * interface table).
 */

/** [listNetworkInterfaces] on the main-like thread. */
class NetworkInterfacesMainThreadSafetyTest {
    @Test
    fun listNetworkInterfacesDoesNotBlock() =
        runOnMainLike {
            listNetworkInterfaces()
            assertOnMainLike("listNetworkInterfaces")
        }
}

/** [NetworkMonitor.open], a read of its state, and [NetworkMonitor.close], on the main-like thread. */
class NetworkMonitorOpenMainThreadSafetyTest {
    @Test
    fun openReadAndCloseDoNotBlock() =
        runOnMainLike {
            val monitor = NetworkMonitor.open()
            assertOnMainLike("NetworkMonitor.open")
            monitor.state.value
            monitor.close()
        }
}

/** [NetworkMonitor.shared] on the main-like thread: the first call builds it, the second reuses it. */
class NetworkMonitorSharedMainThreadSafetyTest {
    @Test
    fun sharedDoesNotBlock() =
        runOnMainLike {
            val first = NetworkMonitor.shared()
            assertOnMainLike("NetworkMonitor.shared")
            assertSame(first, NetworkMonitor.shared(), "shared() must hand out one monitor")
            assertOnMainLike("NetworkMonitor.shared, second call")
        }
}
