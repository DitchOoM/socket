package com.ditchoom.tcp

import com.ditchoom.transport.IoFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.isNodeJs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

/**
 * Public-API smoke tests for the JS target, covering BOTH runtimes the one jsTest binary runs under:
 * Node (jsNodeTest) and the browser (jsBrowserTest). The TCP socket suites are excluded from the
 * browser task (no raw-socket surface there — see the `browser { }` filter in the root build), so the
 * browser side of the public contract — that `allocate()` answers [IoFault.NoSockets] — was only
 * worked around, never asserted. These pin it per-runtime via [isNodeJs].
 *
 * Synchronous entry points, so plain `@Test` (no coroutine runner).
 */
class JsSocketSmokeTests {
    @Test
    fun tcpIsAvailableOnlyOnNode() {
        assertEquals(isNodeJs, tcpAvailable())
    }

    @Test
    fun clientSocketAllocate_constructsOnNode_throwsInBrowser() {
        if (isNodeJs) {
            // Node has net.Socket — allocate() must hand back a real client socket.
            assertNotNull(TcpConnection.allocate(), "Node must construct a NodeTcpConnection")
        } else {
            assertEquals(IoFault.NoSockets, assertFailsWith<TransportException> { TcpConnection.allocate() }.failure)
        }
    }

    @Test
    fun serverSocketAllocate_constructsOnNode_throwsInBrowser() {
        if (isNodeJs) {
            assertNotNull(PlatformTcpListener.allocate(), "Node must construct a NodeTcpListener")
        } else {
            assertEquals(IoFault.NoSockets, assertFailsWith<TransportException> { PlatformTcpListener.allocate() }.failure)
        }
    }
}
