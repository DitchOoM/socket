package com.ditchoom.io.testkit.contract

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.datagram.DatagramNegotiation
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.io.testkit.JupiterTest
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The endpoint of a negotiated answer; a test that needed datagrams fails when the peer did not agree to them. */
@ExperimentalIoApi
fun DatagramNegotiation.negotiated(): Datagrams.OnePeer =
    when (this) {
        is DatagramNegotiation.Negotiated -> datagrams
        DatagramNegotiation.NotNegotiated -> kotlin.test.fail("datagrams were not negotiated")
    }

/**
 * Two real connections to the same kind of peer, one configured to carry datagrams and one configured not to: the answers a
 * transport's `datagrams` gives for each.
 */
@ExperimentalIoApi
interface DatagramNegotiationRig {
    /** The `datagrams` answer of a connection whose peer carries datagrams. */
    val carrying: DatagramNegotiation

    /** The `datagrams` answer of a connection whose peer does not. */
    val notCarrying: DatagramNegotiation

    /** Ends the rig: closes every connection it made. */
    suspend fun close()
}

/**
 * What every transport's `datagrams` answers, whatever carries it:
 *
 * - a peer that carries datagrams is [DatagramNegotiation.Negotiated], with room (`maxPayload` above zero) and a send that is taken;
 * - a peer that does not is [DatagramNegotiation.NotNegotiated]: there is no endpoint, so no send can answer `TooBig` forever.
 *
 * The checks run under JUnit 4 and JUnit 5 alike: each test carries both frameworks' annotation.
 */
@ExperimentalIoApi
abstract class DatagramNegotiationContract {
    /** A fresh pair of connections for every test. */
    protected abstract suspend fun rig(): DatagramNegotiationRig

    private suspend fun withRig(body: suspend (DatagramNegotiationRig) -> Unit) {
        val rig = rig()
        try {
            body(rig)
        } finally {
            rig.close()
        }
    }

    @Test
    @JupiterTest
    fun aPeerThatCarriesDatagramsIsNegotiatedWithRoomToSend() =
        runTest {
            withRig { rig ->
                val endpoint = assertIs<DatagramNegotiation.Negotiated>(rig.carrying).datagrams
                assertTrue(endpoint.maxPayload.inWholeBytes > 0, "a negotiated endpoint has room for a datagram")
                val payload = BufferFactory.Default.allocate(8.bytes)
                try {
                    repeat(8) { payload.writeByte(it.toByte()) }
                    payload.resetForRead()
                    assertEquals(DatagramSend.Sent, endpoint.send(payload))
                } finally {
                    payload.freeIfNeeded()
                }
            }
        }

    @Test
    @JupiterTest
    fun aPeerThatDoesNotCarryDatagramsIsNotNegotiated() =
        runTest {
            withRig { rig ->
                assertEquals(DatagramNegotiation.NotNegotiated, rig.notCarrying)
            }
        }
}
