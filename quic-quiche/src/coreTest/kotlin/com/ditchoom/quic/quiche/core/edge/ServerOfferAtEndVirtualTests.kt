package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.seconds

/**
 * Which connections an accept never gets, on a real core client and server on virtual time: one that ended with nothing to read while it
 * waited or in the serve that completed its handshake, and one that ended before its handshake completed. [CoreOfferedWhenEndedVirtualTests]
 * has those it gets.
 */
class ServerOfferAtEndVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    @Test
    fun aConnectionWhoseClientClosedInTheServeThatCompletedItsHandshakeIsNeverAccepted() {
        val seen = FirstCompletion()
        VirtualPair.with(options, start = PairStart.Started, serverApi = { seen.over(it) }) { pair ->
            pair.hold(End.Server)
            pair.runUntil { pair.heldFrom(End.Server) > 0 }
            pair.hold(End.Client)
            pair.release(End.Server)
            pair.runUntil { pair.client.connection.state.value is ConnectionPhase.Established }
            val finished = pair.heldFrom(End.Client)
            pair.client.connection.closeNow(QuicError.ApplicationError(APP_CODE))
            pair.runUntil { pair.heldFrom(End.Client) > finished }
            pair.release(End.Client)
            pair.runFor(pair.oneWay * 6)
            assertEquals(Completion.WhileClosing, seen.completion, "the client's close arrived with its last handshake flight")
            pair.assertNothingToAccept(this)
        }
    }

    @Test
    fun aConnectionWhoseHandshakeCompletedIsNotAcceptedOnceItsClientClosed() {
        VirtualPair.with(options) { pair ->
            pair.client.connection.closeNow(QuicError.ApplicationError(APP_CODE))
            pair.runFor(pair.oneWay * 6)
            pair.assertNothingToAccept(this)
        }
    }

    @Test
    fun aConnectionWhoseClientClosedBeforeItsHandshakeCompletedIsNeverOffered() {
        val seen = FirstCompletion()
        VirtualPair.with(options, start = PairStart.Started, serverApi = { seen.over(it) }) { pair ->
            pair.hold(End.Server)
            pair.runUntil { pair.heldFrom(End.Server) > 0 }
            pair.client.connection.closeNow(QuicError.NoError)
            pair.runUntil { pair.client.connection.end() is EdgeEnd.Ended }
            pair.runFor(pair.oneWay * 6)
            assertEquals(Completion.Never, seen.completion, "the server's handshake never completed")
            pair.assertNothingToAccept(this)
        }
    }

    private suspend fun VirtualPair.assertNothingToAccept(scope: CoroutineScope) {
        // Past the bound of a handshake whose client is gone.
        runUntil(within = 30.seconds) { server.parts.connections == 0 }
        val accept = scope.async { server.accept() }
        runFor(oneWay * 6)
        assertFalse(accept.isCompleted, "a connection that had ended was accepted")
        accept.cancel()
    }

    /** Whether the server's quiche reported its handshake complete, and whether it had already closed by then. */
    private enum class Completion { Never, WhileOpen, WhileClosing }

    /** The server's api: notes how things stood the first time quiche said its handshake was complete. */
    private class FirstCompletion {
        var completion = Completion.Never
            private set

        fun over(inner: QuicheApi): QuicheApi =
            object : QuicheApi by inner {
                override fun connIsEstablished(conn: QuicheConn): Boolean {
                    val established = inner.connIsEstablished(conn)
                    if (established && completion == Completion.Never) {
                        val closing = inner.connIsDraining(conn) || inner.connIsClosed(conn)
                        completion = if (closing) Completion.WhileClosing else Completion.WhileOpen
                    }
                    return established
                }
            }
    }

    private companion object {
        const val APP_CODE = 0x2AL
    }
}
