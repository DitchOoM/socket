package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.network.StandbyLink
import com.ditchoom.quic.quiche.core.testing.withLo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * A peer whose new address failed validation and that goes on sending from it: the server follows it again (RFC 9000
 * §9.3) with a fresh validation, and the connection lives. A path that failed is a new address the next time.
 */
class FailedPathRevalidationTests {
    @Test
    fun aPeerStillOnAnAddressWhoseValidationFailedIsFollowedAgain() {
        val server = ServerConn()
        VirtualPair.with(STANDBY_OPTIONS.withStandbyLink(StandbyLink.OnDemand), serverApi = { server.over(it) }) { pair ->
            val run = StandbyRun(pair, ScriptedStandby())
            val echo = run.echoing(this)
            try {
                pair.runFor(5.seconds)
                // The NAT rebinds the client; nothing the server sends arrives until its validation of the new address
                // has failed and it has gone back to the old one, which the client no longer sends from.
                pair.natSees = { key -> key.withLo(REBOUND_HOST) }
                pair.lose(End.Server, Int.MAX_VALUE)
                pair.runFor(VALIDATION_FAILED)
                pair.lose(End.Server, 0)
                pair.runFor(5.seconds)
                assertEquals(null, server.localError(), "the server closed the connection itself")
                assertIs<EdgeEnd.Open>(pair.client.connection.end(), "the connection ended")
            } finally {
                echo.cancel()
            }
        }
    }

    private companion object {
        /** Past the server's validation of the new address: three probe timeouts, each backed off. */
        val VALIDATION_FAILED = 10.seconds

        /** 127.0.0.10. */
        const val REBOUND_HOST = 0x7F00000AL
    }
}
