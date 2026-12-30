package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.ClientMigration
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicMigration
import com.ditchoom.quic.ServerMigration
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * What the handshake says of moving ([com.ditchoom.quic.QuicHandshakeFacts.migration]) on both ends of real cores over virtual time: each
 * end reads what it chose and what the other sent. A client that never moves sends nothing, which the server proves by reading `Possible`.
 */
class CoreMigrationFactVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    @Test
    fun aClientThatMovesWhenPossibleAndAServerThatAllowsItBothReadPossible() =
        VirtualPair.with(options) { pair ->
            val server = pair.accept()
            assertEquals(
                QuicMigration.Possible,
                pair.client.connection
                    .settledPublic()
                    .handshake.migration,
            )
            assertEquals(QuicMigration.Possible, server.settledPublic().handshake.migration)
        }

    @Test
    fun aServerThatForbidsIsReadAsForbiddingByTheClientAndSwitchedOffByItself() =
        VirtualPair.with(options, serverOptions = { it.withMigration(ServerMigration.Forbidden) }) { pair ->
            val server = pair.accept()
            assertEquals(
                QuicMigration.PeerForbids,
                pair.client.connection
                    .settledPublic()
                    .handshake.migration,
            )
            assertEquals(QuicMigration.SwitchedOff, server.settledPublic().handshake.migration)
        }

    /** The client's own choice is read first, and its server, which was sent no `disable_active_migration`, can still be moved to. */
    @Test
    fun aClientThatNeverMovesReadsSwitchedOffAndItsServerReadsPossibleForItSentNothing() =
        VirtualPair.with(options.withMigration(ClientMigration.Never)) { pair ->
            val server = pair.accept()
            assertEquals(
                QuicMigration.SwitchedOff,
                pair.client.connection
                    .settledPublic()
                    .handshake.migration,
            )
            assertEquals(QuicMigration.Possible, server.settledPublic().handshake.migration)
        }

    @Test
    fun whatAnEndChoseIsReadBeforeWhatItsPeerSent() =
        VirtualPair.with(
            options.withMigration(ClientMigration.Never),
            serverOptions = { it.withMigration(ServerMigration.Forbidden) },
        ) { pair ->
            val server = pair.accept()
            assertEquals(
                QuicMigration.SwitchedOff,
                pair.client.connection
                    .settledPublic()
                    .handshake.migration,
            )
            assertEquals(QuicMigration.SwitchedOff, server.settledPublic().handshake.migration)
        }
}
