package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.forServer
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A core server stopped and replaced inside one [VirtualPair], on the native stack where this runtime has one: a loop
 * stopped twice releases its poller, socket and memory once, so the process survives to the pair's end.
 */
class CoreServerRestartTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    @Test
    fun aServerStoppedInsideThePairIsStoppedAgainAtItsEndWithoutAReleaseTwice() =
        VirtualPair.with(options) { pair ->
            pair.stopServer()
            pair.stopServer()
        }

    @Test
    fun aRestartedServerAcceptsTheReconnectedClient() =
        VirtualPair.with(options) { pair ->
            pair.restartServer(options.forServer())
            val client = pair.reconnect(options)
            pair.runUntil { client.connection.state.value is com.ditchoom.quic.quiche.core.edge.ConnectionPhase.Established }
            // The server establishes once the client's last handshake flight arrives.
            pair.runFor(pair.oneWay * 4)
            assertTrue(pair.accept().end() is EdgeEnd.Open)
        }
}
