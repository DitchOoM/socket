package com.ditchoom.tcp

import com.ditchoom.transport.IoFault
import com.ditchoom.transport.TransportException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Public-API smoke tests for the wasmJs target. The shared TCP socket suites can't run here — wasmJs
 * has no raw-socket surface, so every socket operation throws — which left wasmJs with effectively zero
 * asserted coverage of its own actuals. These tests pin the wasmJs-specific public contract directly:
 * the capability surface a browser/WASM consumer sees, and the documented unsupported-operation throws.
 *
 * All entry points here are synchronous, so no coroutine test runner is needed (and unlike the
 * commonTest harness's `runTestNoTimeSkipping`, these deliberately do NOT swallow
 * `UnsupportedOperationException` — asserting it is the point).
 */
class WasmJsSocketSmokeTests {
    @Test
    fun tcpIsNotAvailableInTheBrowser() {
        assertTrue(!tcpAvailable())
    }

    @Test
    fun clientSocketAllocate_saysThatThereAreNoSockets() {
        assertEquals<Any>(IoFault.NoSockets, assertFailsWith<TransportException> { TcpConnection.allocate() }.failure)
    }

    @Test
    fun serverSocketAllocate_saysThatThereAreNoSockets() {
        assertEquals<Any>(IoFault.NoSockets, assertFailsWith<TransportException> { PlatformTcpListener.allocate() }.failure)
    }
}
