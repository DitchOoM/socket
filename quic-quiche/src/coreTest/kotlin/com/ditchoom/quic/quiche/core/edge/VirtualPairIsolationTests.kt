package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicFullHandshakeReason
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.forServer
import com.ditchoom.quic.session.QuicSessionKey
import com.ditchoom.quic.session.QuicSessionMemory
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * A pair's client takes no ticket another test left in the process's session store: the system hands a later server
 * the port an earlier one had, and the store keys tickets by name and port (CI: `FullHandshake(TicketNotResumed)` where
 * `NoTicketOffered` was expected, and a second stream opened through a limit of one).
 */
class VirtualPairIsolationTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    @Test
    fun aPairsClientOffersNoTicketAnotherTestLeftInTheProcessStore() =
        VirtualPair.with(options) { pair ->
            pair.runUntil { pair.client.connection.sessionTicket.value is QuicSessionTicketState.Issued }
            val ticket = assertIs<QuicSessionTicketState.Issued>(pair.client.connection.sessionTicket.value).ticket
            pair.restartServer(options.forServer())
            // Another test's ticket for the port the new server took.
            QuicSessionMemory.Process.keep(QuicSessionKey.of(Host("localhost"), Port(pair.server.port), options), ticket)
            val client = pair.reconnect(options).connection
            pair.runUntil { client.state.value is ConnectionPhase.Established }
            assertEquals(QuicResumptionOutcome.FullHandshake(QuicFullHandshakeReason.NoTicketOffered), client.resumption)
        }

    /**
     * A client's port on the link is the pair's to give, never a draw of the host's stack, which may hand the next client the port the last
     * one left: declared dead by its test, it silenced the new client too, whose handshake then timed out with every datagram lost.
     */
    @Test
    fun everyClientOfAPairHasAPortNoneHadBeforeAndEveryRunGivesTheSame() {
        val runs =
            List(2) {
                val ports = ArrayList<Int>()
                VirtualPair.with(options) { pair ->
                    ports += pair.clientPort()
                    repeat(2) {
                        pair.deadClientPorts += pair.clientPort()
                        val client = pair.reconnect(options).connection
                        ports += pair.clientPort()
                        pair.runUntil { client.state.value is ConnectionPhase.Established }
                    }
                }
                ports
            }
        assertEquals(3, runs.first().toSet().size, "a port came twice: ${runs.first()}")
        assertEquals(runs.first(), runs.last(), "the ports differ from run to run, so something outside the pair drew them")
    }
}
