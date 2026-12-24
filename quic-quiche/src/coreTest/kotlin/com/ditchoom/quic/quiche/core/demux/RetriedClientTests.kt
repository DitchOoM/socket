package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.io.LocalStall
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.demux.BusyKit.answer
import com.ditchoom.quic.quiche.core.demux.BusyKit.host
import com.ditchoom.quic.quiche.core.demux.BusyKit.initial
import com.ditchoom.quic.quiche.core.demux.BusyKit.retried
import com.ditchoom.quic.quiche.core.life.ConnEnd
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A client that was answered with a Retry goes on under the id the server picked (RFC 9000 section 17.2.5.2), but the copies of its
 * first Initial that its timer sent before the Retry came still name the id it chose. Whichever of them the server reads when,
 * calm again, the client has one connection. The bound is 64: busy begins at 16 held or unfinished and ends below 8.
 */
class RetriedClientTests {
    private val client = host(500)
    private val first = BusyKit.dcid(0x77, 1)

    /** The server was busy when it read the client's first Initial, answered it with a Retry, and is calm again. */
    private fun retriedThenCalm(): ServerRig {
        val rig = BusyKit.rig()
        repeat(16) { rig.io.arrive(initial(BusyKit.dcid(0x11, it)), host(1 + it)) }
        rig.pass()
        rig.io.arrive(initial(first), client)
        rig.pass()
        assertEquals(1, retried(rig, client).size, "read while busy: a Retry")
        rig.conns.forEach { it.endWithLoop(ConnEnd.ServerClosed) }
        rig.pass()
        assertEquals(0, rig.demux.connections)
        return rig
    }

    private fun connectionsOf(
        rig: ServerRig,
        peer: PathKey = client,
    ) = rig.accepted.count { it.peer == peer }

    private fun redeemed(rig: ServerRig) = retried(rig, client).first().let { initial(it.newDcid, it.token) }

    /** The connection the server has now is the one the client goes on with, under the id its Retry named. */
    private fun assertServesTheIdOfTheRetry(rig: ServerRig) {
        assertEquals(1, rig.demux.connections, "one client, one connection")
        val routed = rig.counts.routed
        rig.io.arrive(redeemed(rig), client)
        rig.pass()
        assertEquals(1, rig.demux.connections)
        assertEquals(routed + 1, rig.counts.routed, "what the client sends reaches it")
    }

    @Test
    fun copiesOfTheFirstInitialHeldAheadOfTheOneWithTheTokenStartNothing() {
        val rig = retriedThenCalm()
        rig.io.arrive(initial(first), client)
        rig.io.arrive(initial(first), client)
        rig.io.arrive(redeemed(rig), client)
        rig.pass()
        assertEquals(1, connectionsOf(rig))
        assertServesTheIdOfTheRetry(rig)
        assertEquals(2L, rig.counts.droppedUnknown, "both copies were dropped")
        assertEquals(1L, rig.demux.handshakesInProgress())
    }

    @Test
    fun aCopyHeldBehindTheInitialWithTheTokenStartsNothing() {
        val rig = retriedThenCalm()
        rig.io.arrive(redeemed(rig), client)
        rig.io.arrive(initial(first), client)
        rig.pass()
        assertEquals(1, connectionsOf(rig))
        assertServesTheIdOfTheRetry(rig)
        assertEquals(1L, rig.counts.droppedUnknown)
    }

    @Test
    fun aConnectionThatACopyStartedEndsWhenTheClientComesWithTheToken() {
        val rig = retriedThenCalm()
        rig.io.arrive(initial(first), client)
        rig.pass()
        assertEquals(1, connectionsOf(rig), "nothing says yet that the client took the Retry")
        rig.io.arrive(redeemed(rig), client)
        rig.pass()
        assertServesTheIdOfTheRetry(rig)
        assertEquals(1L, rig.demux.handshakesInProgress(), "the one it left holds no slot")
        rig.io.arrive(initial(first), client)
        rig.pass()
        assertEquals(1, rig.demux.connections)
        assertEquals(2, connectionsOf(rig), "a later copy starts nothing")
    }

    @Test
    fun aCopyReadWhileTheConnectionLivesIsDroppedAndNotHandedToIt() {
        val rig = retriedThenCalm()
        answer(rig, client)
        rig.io.arrive(initial(first), client)
        rig.pass()
        assertEquals(1, connectionsOf(rig))
        assertEquals(0L, rig.counts.routed, "its keys come from the id of the Retry: the connection could not read the copy")
        assertEquals(1L, rig.counts.droppedUnknown)
    }

    @Test
    fun aCopyReadAfterTheConnectionEndedStartsNothingAndNoRouteIsLeft() {
        val rig = retriedThenCalm()
        answer(rig, client)
        rig.conns.last().endWithLoop(ConnEnd.ServerClosed)
        rig.pass()
        assertEquals(0, rig.demux.connections)
        assertEquals(0, rig.demux.routes, "no id of an ended connection stays routed")
        rig.io.arrive(initial(first), client)
        rig.pass()
        assertEquals(1, connectionsOf(rig))
    }

    @Test
    fun aHandshakeThatTimedOutStartsAgainWithTheTokenAndNotWithACopyOfTheFirstInitial() {
        val rig = retriedThenCalm()
        answer(rig, client)
        rig.conns.last().endWithLoop(ConnEnd.IdleTimeout(LocalStall.Unsupported))
        rig.pass()
        rig.io.arrive(initial(first), client)
        rig.pass()
        assertEquals(1, connectionsOf(rig), "the client left that id")
        rig.io.arrive(redeemed(rig), client)
        rig.pass()
        assertEquals(2, connectionsOf(rig), "the client is still trying, and is served again")
        assertServesTheIdOfTheRetry(rig)
        rig.io.arrive(initial(first), client)
        rig.pass()
        assertEquals(1, rig.demux.connections)
        rig.conns.last().endWithLoop(ConnEnd.ServerClosed)
        rig.pass()
        assertEquals(0, rig.demux.routes)
    }

    @Test
    fun aSecondRetrysTokenForTheSameFirstInitialStartsNoSecondConnection() {
        val rig = BusyKit.rig(validation = AddressValidation.Retry())
        rig.io.arrive(initial(first), client)
        rig.io.arrive(initial(first), client)
        rig.pass()
        val retries = retried(rig, client)
        assertEquals(2, retries.size)
        rig.io.arrive(initial(retries[0].newDcid, retries[0].token), client)
        rig.io.arrive(initial(retries[1].newDcid, retries[1].token), client)
        rig.pass()
        assertEquals(1, connectionsOf(rig), "a client takes one Retry for one attempt")
        assertServesTheIdOfTheRetry(rig)
    }

    @Test
    fun aTokenDoesNotEndAnotherAddressesConnectionThatHasTheSameFirstId() {
        val rig = retriedThenCalm()
        val other = host(501)
        rig.io.arrive(initial(first), other)
        rig.pass()
        rig.io.arrive(redeemed(rig), client)
        rig.pass()
        assertEquals(1, connectionsOf(rig, other))
        assertEquals(1, rig.demux.connections)
        rig.io.arrive(initial(first), other)
        rig.pass()
        assertEquals(1L, rig.counts.routed, "the other client's connection goes on")
    }

    @Test
    fun aTokenDoesNotEndAConnectionWhoseHandshakeCompleted() {
        val stub = RetryingStub()
        val rig = BusyKit.rig(stub = stub, validation = AddressValidation.WhenBusy())
        repeat(16) { rig.io.arrive(initial(BusyKit.dcid(0x11, it)), host(1 + it)) }
        rig.pass()
        rig.io.arrive(initial(first), client)
        rig.pass()
        rig.conns.forEach { it.endWithLoop(ConnEnd.ServerClosed) }
        rig.pass()
        stub.inner.established = true
        rig.io.arrive(initial(first), client)
        rig.pass()
        rig.io.arrive(redeemed(rig), client)
        rig.pass()
        assertEquals(1, connectionsOf(rig), "its client heard the server, so the token is not that client's")
        assertEquals(1, rig.demux.connections)
    }
}
