@file:OptIn(com.ditchoom.transport.tls.InsecureTlsApi::class) // a verifier alone decides

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.EarlyDataRule
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicFullHandshakeReason
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.quiche.TrustTestMaterial
import com.ditchoom.quic.session.QuicEarlyDataOutcome
import com.ditchoom.quic.session.QuicEarlyDataRejection
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionCache
import com.ditchoom.quic.session.QuicSessionKey
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.quic.session.SessionTrust
import com.ditchoom.quic.session.TicketOffer
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.ServerCertVerdict
import com.ditchoom.transport.tls.TrustedRoots
import kotlinx.coroutines.CoroutineScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * A ticket belongs to the certificate check it was won under: offered under another one it is not sent, the handshake is full and the server's
 * certificate is looked at. A real core client and server on virtual time.
 */
class TicketCheckVirtualTests {
    @Test
    fun aTicketWonUnderNoCheckIsNotOfferedToAServerTheRootsDoNotKnow() =
        VirtualPair.with(options(SKIPPED)) { pair ->
            val ticket = ticketOf(pair, options(SKIPPED))
            val strict = options(ROOTS).withResumption(QuicResumption.Resume(ticket))
            val connect = connectOf(pair.reconnect(strict), strict)
            pair.runUntil { connect.done() }
            assertNotEquals(RETURNED, connect.outcome)
        }

    @Test
    fun theEarlyDataOfSuchATicketNeitherRunsNorLeaves() =
        VirtualPair.with(options(SKIPPED), serverOptions = { it.withEarlyDataRule(EarlyDataRule.Accepted) }) { pair ->
            val ticket = ticketOf(pair, options(SKIPPED))
            var ran = 0
            val strict = options(ROOTS).withResumption(QuicResumption.ResumeWithEarlyData(ticket) { ran++ })
            val connect = connectOf(pair.reconnect(strict), strict)
            pair.runUntil { connect.done() }
            assertNotEquals(RETURNED, connect.outcome)
            assertEquals(0, ran, "the block of a connection whose server was refused")
        }

    /** The control: under the check it was won under, the ticket resumes, also after it was stored and restored. */
    @Test
    fun aTicketIsOfferedUnderItsOwnCheck() =
        VirtualPair.with(options(SKIPPED)) { pair ->
            val ticket = ticketOf(pair, options(SKIPPED))
            assertEquals(RESUMED, resumedWith(pair, SKIPPED, ticket))
            assertEquals(RESUMED, resumedWith(pair, SKIPPED, stored(newestOf(pair))))
        }

    /** The server passes the second check too, so the connection is made: by a full handshake, which says why. */
    @Test
    fun theApplicationIsToldThatItsTicketWasNotOffered() =
        VirtualPair.with(options(SKIPPED)) { pair ->
            val ticket = ticketOf(pair, options(SKIPPED))
            assertEquals(ANOTHER_CHECK, resumedWith(pair, TRUSTING, ticket))
            // Won under the full handshake that was made instead: it belongs to that check, and to no other.
            val second = newestOf(pair)
            assertEquals(RESUMED, resumedWith(pair, TRUSTING, second))
            assertEquals(ANOTHER_CHECK, resumedWith(pair, SKIPPED, newestOf(pair)))
        }

    /** What a resumed connection receives belongs to the check of the session's first handshake, which is the one it was offered under. */
    @Test
    fun aTicketOfAResumedConnectionKeepsTheCheckOfTheFirst() =
        VirtualPair.with(options(SKIPPED)) { pair ->
            assertEquals(RESUMED, resumedWith(pair, SKIPPED, ticketOf(pair, options(SKIPPED))))
            assertEquals(ANOTHER_CHECK, resumedWith(pair, TRUSTING, newestOf(pair)))
        }

    @Test
    fun aTicketOfAnotherServerNameIsNotOffered() =
        VirtualPair.with(options(SKIPPED)) { pair ->
            val session = sessionOf(ticketOf(pair, options(SKIPPED)))
            val ticket = QuicSessionTicket.issued(session, PROTOCOL, SessionTrust.of(Host("other.test"), SKIPPED, emptyList()))
            assertEquals(ANOTHER_CHECK, resumedWith(pair, SKIPPED, ticket))
        }

    /** The form before the check was part of it: the engine's session alone. */
    @Test
    fun aTicketStoredWithoutItsCheckIsNotOffered() =
        VirtualPair.with(options(SKIPPED)) { pair ->
            val ticket = ticketOf(pair, options(SKIPPED))
            assertEquals(UNREADABLE, resumedWith(pair, SKIPPED, QuicSessionTicket.restore(sessionOf(ticket), PROTOCOL)))
            assertEquals(UNREADABLE, resumedWith(pair, SKIPPED, QuicSessionTicket.restore("no".toReadBuffer(), PROTOCOL)))
        }

    /** A cache may answer whatever it likes for a key: the ticket itself says where it belongs. */
    @Test
    fun aCacheThatHandsOutATicketOfAnotherCheckDoesNotHaveItOffered() =
        VirtualPair.with(options(SKIPPED)) { pair ->
            val cache = OneTicket(ticketOf(pair, options(SKIPPED)))
            val told = connected(pair, options(TRUSTING).withSessionStore(QuicSessionStore.Supplied(cache)))
            assertEquals(ANOTHER_CHECK, told)
        }

    /** The block of an early-data connect whose ticket was not offered: once, after the server passed its check, as ordinary data. */
    @Test
    fun theEarlyDataBlockRunsOnceWhenTheServerPassedItsCheck() =
        VirtualPair.with(options(SKIPPED), serverOptions = { it.withEarlyDataRule(EarlyDataRule.Accepted) }) { pair ->
            val ticket = ticketOf(pair, options(SKIPPED))
            var ran = 0
            val again = options(TRUSTING).withResumption(QuicResumption.ResumeWithEarlyData(ticket) { ran++ })
            val client = pair.reconnect(again)
            val connect = connectOf(client, again)
            pair.runUntil { connect.done() }
            assertEquals(RETURNED, connect.outcome)
            assertEquals(1, ran)
            assertEquals(ANOTHER_CHECK, client.connection.resumption)
        }

    /** Connects [pair]'s next client with [check], offering [ticket], and answers what the handshake made of it. */
    private suspend fun CoroutineScope.resumedWith(
        pair: VirtualPair,
        check: CertificateCheck,
        ticket: QuicSessionTicket,
    ): QuicResumptionOutcome = connected(pair, options(check).withResumption(QuicResumption.Resume(ticket)))

    private suspend fun CoroutineScope.connected(
        pair: VirtualPair,
        options: QuicClientOptions,
    ): QuicResumptionOutcome {
        val client = pair.reconnect(options)
        val connect = connectOf(client, options)
        pair.runUntil { connect.done() }
        assertEquals(RETURNED, connect.outcome)
        return client.connection.resumption
    }

    private fun options(check: CertificateCheck) =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(PROTOCOL))
            .withCertificateCheck(check)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withSessionStore(QuicSessionStore.NotKept)

    /** The ticket of [pair]'s client, whose connect with [options] has run. */
    private suspend fun CoroutineScope.ticketOf(
        pair: VirtualPair,
        options: QuicClientOptions,
    ): QuicSessionTicket {
        val connect = connectOf(pair.client, options)
        pair.runUntil { connect.done() }
        assertEquals(RETURNED, connect.outcome)
        return newestOf(pair)
    }

    /** The ticket [pair]'s client received. */
    private suspend fun newestOf(pair: VirtualPair): QuicSessionTicket {
        pair.runUntil { pair.client.connection.sessionTicket.value is QuicSessionTicketState.Issued }
        return assertIs<QuicSessionTicketState.Issued>(pair.client.connection.sessionTicket.value).ticket
    }

    private fun stored(ticket: QuicSessionTicket) = QuicSessionTicket.restore(ticket.serialized(), ticket.protocol)

    /** The engine's own form of the session of [ticket], which was won under no check. */
    private fun sessionOf(ticket: QuicSessionTicket): ReadBuffer =
        assertIs<TicketOffer.Session>(ticket.offerUnder(SessionTrust.of(Host("localhost"), SKIPPED, emptyList()))).serialized

    private class OneTicket(
        private val ticket: QuicSessionTicket,
    ) : QuicSessionCache {
        override suspend fun take(server: QuicSessionKey): QuicSessionTicketState = QuicSessionTicketState.Issued(ticket)

        override suspend fun keep(
            server: QuicSessionKey,
            ticket: QuicSessionTicket,
        ) = Unit

        override suspend fun restore(
            server: QuicSessionKey,
            ticket: QuicSessionTicket,
        ) = Unit
    }

    private companion object {
        val PROTOCOL = ApplicationProtocol("test")
        val RESUMED: QuicResumptionOutcome =
            QuicResumptionOutcome.Resumed(QuicEarlyDataOutcome.NotAccepted(QuicEarlyDataRejection.NotEnabled))
        val ANOTHER_CHECK: QuicResumptionOutcome =
            QuicResumptionOutcome.FullHandshake(QuicFullHandshakeReason.TicketNotOffered.WonUnderAnotherCheck)
        val UNREADABLE: QuicResumptionOutcome = QuicResumptionOutcome.FullHandshake(QuicFullHandshakeReason.TicketNotOffered.Unreadable)

        /** Another check than none, which the pair's server passes. */
        val TRUSTING: CertificateCheck = CertificateCheck.VerifiersOnly.of(RecordingVerifier(ServerCertVerdict.Trusted))

        val SKIPPED: CertificateCheck = CertificateCheck.Skipped

        /** An authority that did not sign the pair's server. */
        val ROOTS: CertificateCheck =
            CertificateCheck.Required.Default.withRoots(
                TrustedRoots.only(TrustTestMaterial.NAMED_CERT.toReadBuffer()).getOrElse { fail("$it") },
            )
    }
}
