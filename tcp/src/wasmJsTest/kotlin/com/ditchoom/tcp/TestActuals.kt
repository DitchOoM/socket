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

internal actual fun hostLacks(need: HostNeed): String? = null

internal actual fun isWindowsJvm(): Boolean = false

internal actual fun isAndroidRuntime(): Boolean = false

internal actual fun harnessHost(): String = HarnessConfig.host

// Browser/Wasm has no socket access; the write-timeout harness does not apply.
actual fun nonDrainingPeerIsReliable(): Boolean = false
