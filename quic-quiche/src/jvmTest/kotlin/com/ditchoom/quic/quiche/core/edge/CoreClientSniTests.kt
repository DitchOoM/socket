package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.Deadline
import com.ditchoom.quic.network
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConfig
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.testing.assumeNativeStack
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * What a client hands quiche as the server name: the SNI of its ClientHello. RFC 6066 section 3 allows a DNS host name
 * only, so an IP literal, bracketed or not, is sent as no name at all (a null `server_name`), and a host name as itself.
 */
class CoreClientSniTests {
    @Test
    fun anIpv4LiteralIsHandedToQuicheAsNoServerName() = assertNameHanded("127.0.0.1", expectsName = false)

    @Test
    fun anIpv6LiteralIsHandedToQuicheAsNoServerName() = assertNameHanded("::1", expectsName = false)

    @Test
    fun aBracketedIpv6LiteralIsHandedToQuicheAsNoServerName() = assertNameHanded("[::1]", expectsName = false)

    @Test
    fun aHostNameIsHandedToQuicheAsTheServerName() = assertNameHanded("localhost", expectsName = true)

    private fun assertNameHanded(
        serverName: String,
        expectsName: Boolean,
    ) = recordedBlocking {
        assumeNativeStack()
        val api = RecordingApi(platformQuicheApi())
        val loops = LoopSet(1, stack = testNetStack as NetStack.Native)
        try {
            DatagramSocket(0, InetAddress.getLoopbackAddress()).use { silent ->
                runCatching {
                    withContext(Dispatchers.IO) {
                        coreConnect(
                            mismatch = MismatchResponse.Fail,
                            host = "127.0.0.1",
                            port = silent.localPort,
                            serverName = serverName,
                            options = coreTestOptions,
                            factory = BufferFactory.network(),
                            api = api,
                            deadline = ConnectDeadline.after(1.seconds),
                            readPolicy = Deadline.Within(1.seconds),
                            writePolicy = Deadline.Within(1.seconds),
                            wrapIo = { it },
                            loops = loops,
                            flight = TEST_FLIGHT,
                        )
                    }
                }
            }
        } finally {
            loops.close()
        }
        val handed = api.handed.get() ?: fail("the client never asked quiche for a connection")
        if (expectsName) {
            assertNotEquals(0L, handed.address, "$serverName is a host name and is the SNI")
            assertEquals(serverName.length, handed.length)
        } else {
            assertEquals(0L, handed.address, "$serverName is an IP literal and must not be sent as SNI")
        }
    }

    private class Handed(
        val address: Long,
        val length: Int,
    )

    private class RecordingApi(
        private val inner: QuicheApi,
    ) : QuicheApi by inner {
        val handed = AtomicReference<Handed?>(null)

        override fun connect(
            serverNameAddr: Long,
            serverNameLen: Int,
            scidAddr: Long,
            scidLen: Int,
            localAddr: Long,
            localAddrLen: Int,
            peerAddr: Long,
            peerAddrLen: Int,
            config: QuicheConfig,
        ): QuicheConn {
            handed.set(Handed(serverNameAddr, serverNameLen))
            return inner.connect(serverNameAddr, serverNameLen, scidAddr, scidLen, localAddr, localAddrLen, peerAddr, peerAddrLen, config)
        }
    }
}
