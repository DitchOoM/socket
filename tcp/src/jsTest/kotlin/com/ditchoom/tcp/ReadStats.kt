package com.ditchoom.tcp

import com.ditchoom.tcp.harness.HarnessConfig
import com.ditchoom.transport.isNodeJs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.promise
import kotlinx.coroutines.withTimeout
import kotlin.js.Date
import kotlin.time.Duration

actual typealias TestRunResult = Any

@OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
internal actual fun runTestNoTimeSkipping(
    count: Int,
    timeout: Duration,
    block: suspend CoroutineScope.() -> Unit,
): TestRunResult =
    GlobalScope.promise {
        try {
            withTimeout(timeout) {
                block()
            }
        } catch (e: UnsupportedOperationException) {
            if (tcpAvailable()) {
                throw e
            }
        }
    }

// Node binds '::' and dials '::1' as the JVM does; the host either holds an IPv6 loopback address or it does not.
actual fun supportsIPv6(): Boolean =
    js(
        "Object.values(require('os').networkInterfaces()).some(function (addrs) { " +
            "return addrs.some(function (a) { return a.internal && (a.family === 'IPv6' || a.family === 6); }); })",
    ) as Boolean

actual fun currentTimeMillis(): Long = Date.now().toLong()

actual fun isRunningInSimulator(): Boolean = false

// A browser has no sockets and starts no `node`: the same probe the tests that need a TCP socket use (a Node run answers it).
internal actual fun hostLacks(need: HostNeed): String? =
    when (need) {
        HostNeed.NodeTlsServer ->
            if (isNodeJs) null else "a browser run: no sockets, no node process"
        HostNeed.Sockets -> if (isNodeJs) null else "a browser run: no sockets"
        HostNeed.TrustEvaluation, HostNeed.ResetNamedDuringWrites -> null
    }

internal actual fun isAndroidRuntime(): Boolean = false

internal actual fun harnessHost(): String = HarnessConfig.host

internal actual suspend fun awaitQueuedAtListener(
    port: Int,
    connections: Int,
) {
    // No accept-queue length is observable here.
}
