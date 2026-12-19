@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.loop.uring.IoUringManager
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TlsIdentityFault
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.assertFailsWithFailure
import com.ditchoom.transport.tls.TlsIdentity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.seconds

/** A bind that fails is not bound: whatever it had already opened goes with it, whoever called it. */
class LinuxServerBindFailureTests {
    /**
     * The listener's descriptor is adopted (counted) before the TLS identity is read, so an identity that cannot be used failed
     * the bind with the listener still open and counted, and the caller of `LinuxTcpListener.bind` itself holds nothing to close.
     */
    @Test
    fun aBindWhoseTlsIdentityCannotBeUsedLeavesNoListenerCounted() =
        runTestNoTimeSkipping(timeout = 30.seconds) {
            val before = IoUringManager.activeSockets
            val unreadable =
                TlsIdentity.pem(
                    BufferFactory.Default.wrap("not a certificate".encodeToByteArray()),
                    BufferFactory.Default.wrap(AlpnTestCertificate.KEY_PEM.encodeToByteArray()),
                )
            val server = LinuxTcpListener(TcpConfig.server(TransportConfig.Default.leaked(), tls = TlsServerConfig.of(unreadable)))
            val refused =
                assertFailsWithFailure<TransportFailure.Tls.IdentityUnusable> {
                    server.bind(
                        BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                    )
                }
            assertEquals(TlsIdentityFault.Unreadable, refused.fault)
            assertFalse(server.isListening(), "a bind that failed is not listening")
            assertEquals(before, IoUringManager.activeSockets, "the failed bind's listener is still counted open\n${openSocketsReport()}")
        }
}
