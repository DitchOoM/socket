package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.quic.IdleTimeout
import com.ditchoom.socket.quic.PeerVerification
import com.ditchoom.socket.quic.PmtuDiscovery
import com.ditchoom.socket.quic.QuicCloseChoice
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicheApi
import com.ditchoom.socket.quic.QuicheConn
import com.ditchoom.socket.quic.core.life.Life
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * A connection's close returns once quiche freed the connection, which writes its qlog and key log out whole, and that
 * free comes in the serve that sends the CONNECTION_CLOSE: the close never waits out the linger (RFC 9000 §10.2), which
 * answers late packets from its own copy of the close. On virtual time, so a wait on any deadline shows as time passed.
 */
class CloseFreesAtCloseOutVirtualTests {
    private val options =
        QuicOptions(
            applicationProtocols = listOf(ApplicationProtocol("test")),
            peerVerification = PeerVerification.Skipped,
            idleTimeout = IdleTimeout.After(30.seconds),
            pmtuDiscovery = PmtuDiscovery.Off,
        )

    @Test
    fun aClientsCloseReturnsWithQuicheFreedWhileItsLingerStillRuns() {
        val frees = FreeCount()
        VirtualPair.with(options, clientApi = frees::wrap) { pair ->
            pair.accept()
            val public = pair.client.connection.public()
            val asked = pair.now()
            var returned: Returned = Returned.Not
            launch {
                public.close(QuicCloseChoice.Graceful())
                val conn = pair.client.parts.conn
                returned = Returned.At(pair.now(), conn.life(), frees.count)
            }
            pair.runUntil { returned is Returned.At }
            val at = assertIs<Returned.At>(returned)
            assertEquals(1, at.frees, "quiche freed the connection, its qlog and key log whole, before the close returned")
            assertIs<Life.Lingering>(at.life, "the close returned only once the linger was over")
            assertEquals(0L, at.now - asked, "the close waited on a deadline")
        }
    }

    @Test
    fun anAcceptedConnectionsCloseReturnsWithQuicheFreedWhileItsLingerStillRuns() {
        val frees = FreeCount()
        VirtualPair.with(options, serverApi = frees::wrap) { pair ->
            val served = pair.accept().public()
            val asked = pair.now()
            var returned: Returned = Returned.Not
            launch {
                served.close(QuicCloseChoice.Graceful())
                returned = Returned.At(pair.now(), Life.Running, frees.count)
            }
            pair.runUntil { returned is Returned.At }
            val at = assertIs<Returned.At>(returned)
            assertEquals(1, at.frees, "quiche freed the connection, its qlog and key log whole, before the close returned")
            assertEquals(0L, at.now - asked, "the close waited on a deadline")
        }
    }

    /** Whether a close returned, and what held when it did. */
    private sealed interface Returned {
        data object Not : Returned

        class At(
            val now: Long,
            val life: Life,
            val frees: Int,
        ) : Returned
    }

    /** Counts quiche's frees of connections. */
    private class FreeCount {
        var count = 0
            private set

        fun wrap(inner: QuicheApi): QuicheApi =
            object : QuicheApi by inner {
                override fun connFree(conn: QuicheConn) {
                    count++
                    inner.connFree(conn)
                }
            }
    }
}
