package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.KeepAlivePolicy
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.withPort
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Every state in which a connection could be stalled, run through its whole life under the pass budget: a wake that is
 * due must make progress or stop being offered, so no stalled connection keeps the loop passing.
 */
class WakeSweepVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withKeepAlive((KeepAlivePolicy.Every.of(2.seconds) as KeepAlivePolicy.Every.Made.Ok).policy)

    private suspend fun VirtualPair.dark() {
        defaultDark = true
        unbound += clientAddress()
    }

    private suspend fun VirtualPair.life(length: Duration = LIFE) = runFor(length)

    @Test
    fun aClientWhoseHandshakeNeverGetsAnAnswerEndsWithinBudget() =
        VirtualPair.with(options, start = PairStart.Started) { pair ->
            pair.dark()
            pair.life()
        }

    @Test
    fun aServerHandshakeStalledAtTheAmplificationLimitEndsWithinBudget() =
        VirtualPair.with(options, start = PairStart.Started) { pair ->
            pair.runUntil { pair.sentBy(End.Server).isNotEmpty() }
            pair.dark()
            pair.life()
        }

    @Test
    fun aServerHandshakeStalledThenFailedByProcessingEndsWithinBudget() {
        val fault = Fault()
        VirtualPair.with(options, start = PairStart.Started, serverApi = { fault.over(it) }) { pair ->
            pair.runUntil { pair.sentBy(End.Server).isNotEmpty() }
            pair.loseInFlight(End.Server)
            val old = pair.clientAddress()
            pair.unbound += old
            pair.natSees = { old.withPort(old.port + 7) }
            pair.runFor(2.seconds)
            fault.armed = true
            pair.life()
        }
    }

    @Test
    fun anEstablishedPairWhoseLinkWentDarkEndsWithinBudget() =
        VirtualPair.with(options) { pair ->
            pair.accept()
            pair.dark()
            pair.life()
            assertEquals(true, pair.client.connection.end() is EdgeEnd.Ended)
        }

    @Test
    fun anEstablishedPairWithAReadWaitingAndALinkDarkEndsWithinBudget() =
        VirtualPair.with(options) { pair ->
            val server = pair.accept()
            val read = async { runCatching { server.acceptStream() } }
            val opened = async { runCatching { pair.client.connection.openStream() } }
            pair.runFor(1.seconds)
            pair.dark()
            pair.life()
            read.cancel()
            opened.cancel()
        }

    @Test
    fun aWriteBlockedByAFullWindowOnADarkLinkEndsWithinBudget() =
        VirtualPair.with(options) { pair ->
            val server = pair.accept()
            val echo = launch { runCatching { server.acceptStream() } }
            val stream = pair.client.connection.openStream()
            pair.dark()
            val writing =
                launch {
                    runCatching {
                        repeat(64) {
                            val out = BufferPool.io.allocate(64_000.bytes)
                            out.writeBytes(ByteArray(64_000), 0, 64_000)
                            out.resetForRead()
                            // The write copies what it is given: the buffer stays the caller's, and a pooled one goes back.
                            try {
                                stream.writeAvailable(out, 100.seconds)
                            } finally {
                                out.freeNativeMemory()
                            }
                        }
                    }
                }
            pair.life()
            writing.cancel()
            echo.cancel()
        }

    @Test
    fun aCloseWhoseLinkIsDarkLingersWithinBudget() =
        VirtualPair.with(options) { pair ->
            pair.accept()
            pair.dark()
            pair.client.connection.closeNow(com.ditchoom.quic.QuicError.NoError)
            pair.life()
        }

    /**
     * A server whose handshake ended at its bound, with the close it owes unsendable (RFC 9000 section 8.1: three times what
     * the peer's address sent, and the client's address changed): nothing more is read for it, so nothing can change that,
     * and quiche's connection is freed at once and not at its idle timeout.
     */
    @Test
    fun aServerHandshakeThatEndedWithItsCloseUnsendableIsFreedAtOnce() {
        val server = ServerConn()
        VirtualPair.with(options, start = PairStart.Started, serverApi = { server.over(it) }) { pair ->
            pair.runUntil { pair.sentBy(End.Server).isNotEmpty() }
            pair.loseInFlight(End.Server)
            val old = pair.clientAddress()
            pair.unbound += old
            pair.natSees = { old.withPort(old.port + 7) }
            pair.runFor(HANDSHAKE_BOUND + 2.seconds)
            assertEquals(1, server.freed, "the server still holds the connection whose handshake ended at ${pair.now()} ns")
            pair.life(30.seconds)
            assertEquals(1, server.freed, "the late Initials of the client started or freed another connection")
        }
    }

    private class Fault {
        @Volatile var armed = false

        fun over(inner: QuicheApi): QuicheApi =
            object : QuicheApi by inner {
                override fun connRecv(
                    conn: QuicheConn,
                    buf: Long,
                    bufLen: Int,
                    info: QuicheRecvInfo,
                ): Int {
                    if (armed) {
                        armed = false
                        error("a fault")
                    }
                    return inner.connRecv(conn, buf, bufLen, info)
                }
            }
    }

    private companion object {
        val LIFE = 60.seconds
        val HANDSHAKE_BOUND = 10.seconds
    }
}
