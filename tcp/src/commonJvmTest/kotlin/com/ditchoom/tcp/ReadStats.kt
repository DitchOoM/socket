package com.ditchoom.tcp

import com.ditchoom.tcp.harness.HarnessConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.Inet6Address
import java.net.NetworkInterface
import kotlin.time.Duration

actual typealias TestRunResult = Unit

internal actual fun runTestNoTimeSkipping(
    count: Int,
    timeout: Duration,
    block: suspend CoroutineScope.() -> Unit,
): TestRunResult =
    runBlocking {
        try {
            withTimeout(timeout) {
                // Not a view of Default: kotlinx.coroutines 1.11.0 can lose the wake-up of a worker there (#4528), and the timeout with it.
                withContext(Dispatchers.IO.limitedParallelism(count)) {
                    block()
                }
            }
        } catch (e: UnsupportedOperationException) {
            if (tcpAvailable()) throw e
        }
    }

actual fun supportsIPv6(): Boolean =
    try {
        NetworkInterface.getNetworkInterfaces()?.asSequence()?.any { iface ->
            iface.inetAddresses?.asSequence()?.any { it is Inet6Address && !it.isLoopbackAddress } == true
        } == true
    } catch (e: Exception) {
        false
    }

actual fun currentTimeMillis(): Long = System.currentTimeMillis()

actual fun isRunningInSimulator(): Boolean = false

internal actual fun hostLacks(need: HostNeed): String? =
    if (need == HostNeed.ResetNamedDuringWrites && System.getProperty("os.name").startsWith("Windows")) {
        "Windows says WSAECONNABORTED for some resets that interrupt a write"
    } else {
        null
    }

internal actual fun isAndroidRuntime(): Boolean = onAndroidRuntime

internal actual fun harnessHost(): String = HarnessConfig.host

internal actual suspend fun awaitQueuedAtListener(
    port: Int,
    connections: Int,
) {
    // No accept-queue length is observable here.
}
