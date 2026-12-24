package com.ditchoom.quic.quiche

import com.ditchoom.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * A server can hold two paths the client reaches with one id: a NAT rebinds the client's probe, or a path is made again for a late
 * datagram after the first was evicted. When the client retires that id both are left, and the server gives back the id it
 * answers with on each. It used to take the retired id off one of them only, and the other kept one of the client's ids for good.
 */
class RetiredIdOnTwoPathsTests {
    private val env = jvmMigrationSimEnv()

    @Test
    fun aRetiredIdIsTakenOffEveryPathItReached() =
        recordedTest {
            val pair = QuichePairByHand.open(env)
            try {
                pair.handshakeUpToTheClientsFinished(ONE_WAY)
                pair.exchange(ONE_WAY) { true }
                pair.issueSpareCids(pair.server)
                pair.issueSpareCids(pair.client)
                pair.exchange(ONE_WAY) { true }
                val spare = pair.spareDcids(pair.server)
                assertIs<ProbeOutcome.Probed>(pair.probe(PROBED))
                pair.elapse(ONE_WAY)
                pair.deliver(pair.sends(pair.client), pair.server)
                // The NAT gives the probed path a new address: the server sees REBOUND where the client uses PROBED.
                repeat(ROUNDS) {
                    val toClient = pair.sends(pair.server)
                    pair.elapse(ONE_WAY)
                    pair.deliver(toClient.map { it.seenAt(REBOUND, PROBED) }, pair.client)
                    pair.ping(pair.client)
                    val toServer = pair.sends(pair.client)
                    pair.elapse(ONE_WAY)
                    pair.deliver(toServer.map { it.seenAt(PROBED, REBOUND) }, pair.server)
                }
                assertEquals(3L, pair.pathCount(pair.server), pair.pathTable(pair.server))
                assertTrue(pair.spareDcids(pair.server) < spare, "the server answers on the probed paths with ids of the client's")

                assertEquals(0, pair.retirePath(PROBED))
                repeat(ROUNDS) {
                    pair.ping(pair.client)
                    pair.exchange(ONE_WAY) { true }
                    pair.issueSpareCids(pair.client)
                }
                assertEquals(spare, pair.spareDcids(pair.server), "an id stays with a path left: ${pair.pathTable(pair.server)}")
            } finally {
                pair.close()
            }
        }

    private fun QuichePairByHand.Datagram.seenAt(
        from: Int,
        to: Int,
    ) = if (clientEndpoint == from) QuichePairByHand.Datagram(bytes, to) else this

    private companion object {
        const val PROBED = 1
        const val REBOUND = 2
        const val ROUNDS = 8
        val ONE_WAY = 30.milliseconds
    }
}
