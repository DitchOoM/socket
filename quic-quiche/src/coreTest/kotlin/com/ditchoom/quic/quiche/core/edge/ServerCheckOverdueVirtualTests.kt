@file:OptIn(com.ditchoom.transport.tls.InsecureTlsApi::class) // a verifier alone decides

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicHandshakeReached
import com.ditchoom.quic.quiche.HandshakeBudget
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.ServerCertVerifier
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * A connect whose check of its server had not answered when the connect's time ran out failed for that, whatever ended the connection
 * meanwhile: the check of the server had not passed, so what it said as it closed is not why the connect failed. The iOS
 * store took 18 s over one chain on a CI simulator, and the app was told the application error of a server that closed at once.
 */
class ServerCheckOverdueVirtualTests {
    private enum class Server { StaysOpen, ClosesAtOnce }

    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(60.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withSessionStore(QuicSessionStore.NotKept)
            .withCertificateCheck(CertificateCheck.VerifiersOnly.of(ServerCertVerifier { awaitCancellation() }))

    @Test
    fun aCheckThatOutlastsTheConnectOfAnOpenConnectionEndsItAsAHandshakePastItsDeadline() = assertOverdue(Server.StaysOpen)

    @Test
    fun aCheckThatOutlastsTheConnectOfAServerThatClosedAtOnceEndsItAsAHandshakePastItsDeadlineToo() = assertOverdue(Server.ClosesAtOnce)

    private fun assertOverdue(server: Server) =
        VirtualPair.with(options) { pair ->
            val clocks = pair.clocks()
            val budget = HandshakeBudget(BOUND, Until.after(BOUND, clocks))
            val failed = CompletableDeferred<QuicConnectionEnd>()
            val client = pair.client
            launch {
                failed.complete(
                    assertFailsWith<QuicCloseException> {
                        client.check().connected(options.resumption, client.offer, "localhost", options, budget)
                    }.end,
                )
            }
            val accepted = pair.accept()
            when (server) {
                Server.StaysOpen -> Unit
                Server.ClosesAtOnce -> {
                    accepted.closeNow(QuicError.ApplicationError(APP_CODE))
                    pair.runUntil { client.connection.end() is EdgeEnd.Ended }
                }
            }
            assertFalse(failed.isCompleted, "the check has not answered, and the connect has time left")
            pair.runUntil(BOUND + 5.seconds) { failed.isCompleted }
            val end = assertIs<QuicConnectionEnd.TimedOut.Handshake>(failed.await(), "what the connect failed for")
            assertEquals(QuicHandshakeReached.PeerAnswered, end.progress.reached, "the handshake itself completed")
        }

    private companion object {
        const val APP_CODE = 0x2AL
        val BOUND = 10.seconds
    }
}
