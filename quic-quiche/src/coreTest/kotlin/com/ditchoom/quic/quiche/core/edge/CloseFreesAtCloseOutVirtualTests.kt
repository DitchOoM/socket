package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.tls.ApplicationProtocol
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
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    @Test
    fun aClientsCloseReturnsWithQuicheFreedWhileItsLingerStillRuns() {
        val frees = FreeCount()
        VirtualPair.with(options, clientApi = frees::wrap) { pair ->
            pair.accept()
            val public = pair.client.connection.public()
            val asked = pair.now()
            var returned: Returned = Returned.Not
            launch {
                public.close(Shutdown.Graceful())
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
                served.close(Shutdown.Graceful())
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
