package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.quic.quiche.core.demux.AddressValidation
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.testing.withLo
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Gap 4, RFC 9000 section 8.1.2: a server that answers every first Initial with a Retry, and a client whose address changes after
 * the Retry left the server and before the client's second Initial reaches it. The token is the address's: it does not hold for
 * another host, whose Initial is dropped, with the server sending that host nothing over three times what it received. (A change of
 * port alone does not complete either, whatever the token: the handshake keeps to the address it began on, RFC 9000 section 9,
 * `HandshakeRebindVirtualTests`.)
 */
class ScenarioHandshakeVirtualTests {
    @Test
    fun aRetryTokenIsRefusedFromAnotherHostAndTheServerStaysWithinItsLimit() {
        val seen = retried { it.withLo(it.lo + 9) }
        assertFalse(seen.established, "a token minted for one host was taken from another")
        assertTrue(
            seen.sentToMoved <= 3 * seen.receivedFromMoved,
            "sent ${seen.sentToMoved} bytes to a host it received ${seen.receivedFromMoved} from",
        )
    }

    private class Seen(
        val established: Boolean,
        val sentToMoved: Int,
        val receivedFromMoved: Int,
    )

    private fun retried(change: (PeerKey) -> PeerKey): Seen {
        lateinit var seen: Seen
        VirtualPair.with(
            scenarioOptions,
            start = PairStart.Started,
            serverConfig = { ServerConfig(addressValidation = AddressValidation.Retry(), clocks = it) },
        ) { pair ->
            val old = pair.clientAddress()
            pair.runUntil { pair.sentBy(End.Server).isNotEmpty() }
            val moved = change(old)
            pair.unbound += old
            pair.natSees = { moved }
            val established =
                // swallowed-cause-ok: a handshake that never completes is the answer, read from the connection state
                runCatching {
                    pair.runUntil(within = 5.seconds) { pair.client.connection.state.value is ConnectionPhase.Established }
                }.isSuccess
            pair.runFor(1.seconds)
            seen =
                Seen(
                    established,
                    sentToMoved = pair.repliedTo.filter { it.address == moved }.sumOf { it.size },
                    receivedFromMoved = pair.receivedAtServer.filter { it.address == moved }.sumOf { it.size },
                )
        }
        return seen
    }
}
