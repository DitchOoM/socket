package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.quic.quiche.QuicPathStats
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.StubQuicheApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds

/**
 * The test fixture that reads the server's quiche connection must never read it once the core freed it. A read of freed quiche
 * memory is undefined: in CI it aborted the whole test JVM with `unreachable code` in BBRv2's `Mode::network_model` (the freed
 * bytes had been reused, so the `Mode` tag matched no variant and fell to the placeholder arm), and under a scribbling allocator it
 * is a SIGSEGV in `quiche_conn_path_stats`. The failing shape: [HandshakeRebindVirtualTests] read the paths after its server's
 * handshake timed out and the connection was freed.
 */
class ServerConnFreedHandleTests {
    private val freed = HashSet<Long>()
    private var readsOfFreed = 0

    private fun api(server: ServerConn): QuicheApi {
        val stub = StubQuicheApi()
        stub.pathStats =
            listOf(
                QuicPathStats(
                    local = PeerKey.Unknown,
                    remote = PeerKey.Unknown,
                    validationState = 0L,
                    active = true,
                    recv = 0L,
                    sent = 0L,
                    lost = 0L,
                    retrans = 0L,
                    totalPtoCount = 0L,
                    rtt = 10.milliseconds,
                    minRtt = 10.milliseconds,
                    maxRtt = 10.milliseconds,
                    rttvar = 1.milliseconds,
                    cwnd = 12000L,
                    sentBytes = 0L,
                    recvBytes = 0L,
                    lostBytes = 0L,
                    streamRetransBytes = 0L,
                    pmtu = 1200L,
                    deliveryRate = 0L,
                ),
            )
        val watched =
            object : QuicheApi by stub {
                override fun connFree(conn: QuicheConn) {
                    freed += conn.handle
                }

                override fun connPathStats(
                    conn: QuicheConn,
                    pathIdx: Long,
                ): QuicPathStats? {
                    if (conn.handle in freed) readsOfFreed++
                    return stub.connPathStats(conn, pathIdx)
                }

                override fun connLocalError(conn: QuicheConn) = stub.connLocalError(conn).also { if (conn.handle in freed) readsOfFreed++ }
            }
        return server.over(watched)
    }

    @Test fun nothingIsReadOfAConnectionOnceTheCoreFreedItAndWhatWasKnownIsKept() {
        val server = ServerConn()
        val api = api(server)
        val conn = QuicheConn(0x1000L)
        api.connRecv(conn, 0L, 0, QuicheRecvInfo(0x2000L))
        assertEquals(1, server.paths(), "a live connection's paths are read")
        api.connFree(conn)
        assertEquals(1, server.freed)
        assertNull(server.pathStats(0L), "a freed connection answers nothing")
        assertEquals(1, server.paths(), "the paths the connection held when it was freed are kept")
        assertNull(server.localError())
        assertEquals(0, readsOfFreed, "the fixture read a connection after it was freed (a use after free in quiche)")
        assertEquals(-1L, server.spareIds())
    }
}
