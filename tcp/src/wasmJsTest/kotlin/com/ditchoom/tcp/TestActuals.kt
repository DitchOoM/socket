@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.ditchoom.tcp

import com.ditchoom.tcp.harness.HarnessConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.promise
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration

/** The test's promise: kotlin.test waits for a test function's returned promise, and fails the test when it rejects. */
actual typealias TestRunResult = Any

/**
 * Runs [block] on real time, as the JS actual does, and answers its promise for kotlin.test to wait on. Socket
 * operations throw [UnsupportedOperationException] here (no raw sockets in wasmJs), which ends the test as passed.
 */
@OptIn(DelicateCoroutinesApi::class)
internal actual fun runTestNoTimeSkipping(
    count: Int,
    timeout: Duration,
    block: suspend CoroutineScope.() -> Unit,
): TestRunResult =
    GlobalScope.promise {
        try {
            withTimeout(timeout) { block() }
        } catch (_: UnsupportedOperationException) {
            // All socket operations throw UnsupportedOperationException on WASM
        }
        null
    }

actual fun supportsIPv6(): Boolean = false

@JsFun("() => Date.now()")
private external fun jsDateNow(): Double

actual fun currentTimeMillis(): Long = jsDateNow().toLong()

actual fun isRunningInSimulator(): Boolean = false

// A browser has no sockets and starts no `node`: the same probe the tests that need a TCP socket use (a Node run answers it).
internal actual fun hostLacks(need: HostNeed): String? =
    when (need) {
        HostNeed.NodeTlsServer ->
            "a browser run: no sockets, no node process"
        HostNeed.Sockets -> "a browser run: no sockets"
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
