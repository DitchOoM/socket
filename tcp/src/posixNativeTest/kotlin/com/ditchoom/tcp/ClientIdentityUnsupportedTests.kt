package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.transport.ClientSocket
import com.ditchoom.transport.ConnectionFailureReason
import com.ditchoom.transport.TlsConfig
import com.ditchoom.transport.TlsIdentity
import com.ditchoom.transport.TlsIdentityFault
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.Unreachable
import kotlinx.coroutines.test.runTest
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.OsFamily
import kotlin.native.Platform
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A platform that cannot present a client certificate yet says so at connect, typed; it never connects without the identity.
 * Apple presents one ([AppleClientIdentityTests]), so only the other native platforms run this.
 */
@OptIn(ExperimentalNativeApi::class)
class ClientIdentityUnsupportedTests {
    @Test
    fun aClientIdentityFailsTheConnectWithATypedReason() =
        runTest {
            if (Platform.osFamily != OsFamily.LINUX) return@runTest
            val identity = TlsIdentity.pem(BufferFactory.Default.wrap(ByteArray(1)), BufferFactory.Default.wrap(ByteArray(1)))
            val config = TransportConfig.Default.withTls(TlsConfig.Insecure.withClientIdentity(identity))
            val failure = ClientSocket.connect("127.0.0.1", 1, config).fold({ null }, { it })
            assertEquals(
                ConnectionFailureReason.TlsIdentityUnusable(TlsIdentityFault.ClientIdentityUnsupported),
                assertIs<Unreachable>(failure).why,
            )
        }
}
