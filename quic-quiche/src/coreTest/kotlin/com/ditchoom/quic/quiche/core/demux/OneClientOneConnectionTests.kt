package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.demux.BusyKit.answer
import com.ditchoom.quic.quiche.core.demux.BusyKit.host
import com.ditchoom.quic.quiche.core.demux.BusyKit.initial
import com.ditchoom.quic.quiche.core.demux.BusyKit.retried
import com.ditchoom.quic.quiche.core.life.ConnEnd
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * One client, one connection, whatever copies of its Initials arrive in which order, while the server is calm or busy. An
 * Initial that names the id of one the server holds for admission, from the same address, belongs to that one: it is a
 * copy the client's timer sent, or another part of a first flight that takes several datagrams. The bound is 64 here, so
 * busy begins at 16 held or unfinished. Virtual time, a stub for quiche, no sockets.
 */
class OneClientOneConnectionTests {
    private val client = host(500)
    private val first = BusyKit.dcid(0x77, 1)

    /** Fifteen more clients' Initials: read behind one held Initial, they make the server busy within the same read. */
    private fun fifteenOthers(rig: ServerRig) = repeat(15) { rig.io.arrive(initial(BusyKit.dcid(0x11, it)), host(1 + it)) }

    /** The client does what RFC 9000 section 17.2.5.2 has it do with the first Retry it gets, if it got one. */
    private fun answerARetry(rig: ServerRig) {
        if (retried(rig, client).isNotEmpty()) answer(rig, client)
    }

    private fun connectionsOf(
        rig: ServerRig,
        peer: PathKey = client,
    ) = rig.accepted.count { it.peer == peer }

    @Test
    fun twoCopiesReadWhileCalm() {
        val rig = BusyKit.rig()
        rig.io.arrive(initial(first), client)
        rig.io.arrive(initial(first), client)
        rig.pass()
        answerARetry(rig)
        assertEquals(1, connectionsOf(rig))
        assertEquals(1L, rig.counts.routed, "the copy reached the connection the first started")
        assertEquals(0L, rig.counts.retriesSent)
    }

    @Test
    fun aCopyReadWhileBusyAndBeforeTheHeldOneIsStarted() {
        val rig = BusyKit.rig()
        rig.io.arrive(initial(first), client)
        fifteenOthers(rig)
        // The client's timer: the same Initial again, read behind the others and before any held Initial is started.
        rig.io.arrive(initial(first), client)
        rig.pass()
        assertEquals(0, retried(rig, client).size, "the server holds this client's Initial and starts it: no Retry for its copy")
        answerARetry(rig)
        assertEquals(1, connectionsOf(rig))
        assertEquals(16L, rig.counts.accepted)
        assertEquals(1L, rig.counts.routed, "the copy reached the connection the first started")
    }

    /** A ClientHello with a post-quantum key share takes two Initial datagrams: the second must reach the first's connection. */
    @Test
    fun theSecondDatagramOfAFirstFlightReadWhileBusyComesTogetherWithTheFirst() {
        val rig = BusyKit.rig()
        rig.io.arrive(initial(first, size = 1_200), client)
        fifteenOthers(rig)
        rig.io.arrive(initial(first, size = 1_250), client)
        rig.pass()
        assertEquals(0, retried(rig, client).size)
        assertEquals(1, connectionsOf(rig))
        assertEquals(1L, rig.counts.routed, "the second part reached the connection the first part started")
        assertEquals(0L, rig.counts.droppedUnknown)
    }

    @Test
    fun copiesReadWhileBusyWithNothingHeldAreEachAnsweredAndTheClientAnswersOne() {
        val rig = BusyKit.rig()
        fifteenOthers(rig)
        rig.io.arrive(initial(BusyKit.dcid(0x11, 99)), host(99))
        rig.pass()
        rig.io.arrive(initial(first), client)
        rig.io.arrive(initial(first), client)
        rig.pass()
        assertEquals(2, retried(rig, client).size, "nothing of this client is held: each copy is told to come back with a token")
        val retry = retried(rig, client).first()
        // Its Initial with the token, and the copy its timer sends: read together, then once more after the connection began.
        rig.io.arrive(initial(retry.newDcid, retry.token), client)
        rig.io.arrive(initial(retry.newDcid, retry.token), client)
        rig.pass()
        rig.io.arrive(initial(retry.newDcid, retry.token), client)
        rig.pass()
        assertEquals(1, connectionsOf(rig))
        assertEquals(2L, rig.counts.routed, "both copies reached the one connection")
    }

    @Test
    fun aCopyOfTheInitialWithATokenReadAfterItsConnectionEndedStartsNoOther() {
        val rig = BusyKit.rig(validation = AddressValidation.Retry())
        rig.io.arrive(initial(first), client)
        rig.pass()
        val retry = retried(rig, client).single()
        rig.io.arrive(initial(retry.newDcid, retry.token), client)
        rig.pass()
        assertEquals(1, connectionsOf(rig))
        rig.conns.single().endWithLoop(ConnEnd.ServerClosed)
        rig.pass(1)
        assertEquals(0, rig.demux.connections, "the ended connection is gone")
        // Sent before the server answered, read late: its token is still good for nine seconds.
        rig.io.arrive(initial(retry.newDcid, retry.token), client)
        rig.pass(2)
        assertEquals(1, connectionsOf(rig), "the stale Initial started nothing")
        assertEquals(0, rig.demux.connections)
    }

    @Test
    fun anotherAddressNamingAHeldInitialsIdIsNotThatClient() {
        val rig = BusyKit.rig()
        rig.io.arrive(initial(first), client)
        fifteenOthers(rig)
        val stranger = host(501)
        rig.io.arrive(initial(first), stranger)
        rig.pass()
        assertEquals(1, retried(rig, stranger).size, "it is judged as any Initial read while busy: a Retry")
        assertEquals(0, connectionsOf(rig, stranger))
        assertEquals(1, connectionsOf(rig))
    }

    @Test
    fun oneClientsInitialsTakeAtMostFourSlotsOfTheBacklog() {
        val rig = BusyKit.rig()
        rig.io.arrive(initial(first), client)
        fifteenOthers(rig)
        repeat(40) { rig.io.arrive(initial(first), client) }
        rig.pass()
        assertEquals(16L + 3, rig.counts.backlogged, "the sixteen read while calm, and three more of this client's")
        assertEquals(37L, rig.counts.droppedUnknown, "the rest were dropped")
        assertEquals(0L, rig.counts.retriesSent)
        assertEquals(1, connectionsOf(rig))
        assertEquals(16L, rig.counts.accepted)
    }

    @Test
    fun onceTheHeldInitialWasRefusedALaterCopyIsJudgedAsANewInitial() {
        val rig = BusyKit.rig(unencodable = setOf(client))
        rig.io.arrive(initial(first), client)
        fifteenOthers(rig)
        rig.pass()
        assertEquals(0, connectionsOf(rig), "the server cannot encode this client's address: its Initial was refused")
        assertEquals(15L, rig.counts.accepted)
        rig.io.arrive(initial(BusyKit.dcid(0x11, 98)), host(98))
        rig.io.arrive(initial(first), client)
        rig.pass()
        assertEquals(1, retried(rig, client).size, "nothing of it is held any more: read while busy, it gets a Retry")
    }

    @Test
    fun onceTheHeldInitialWasStartedALaterCopyGoesToItsConnectionAndOnceThatEndedNowhere() {
        val rig = BusyKit.rig()
        rig.io.arrive(initial(first), client)
        fifteenOthers(rig)
        rig.pass()
        rig.io.arrive(initial(first), client)
        rig.pass()
        assertEquals(1L, rig.counts.routed, "the copy reached the connection")
        assertEquals(16L, rig.counts.backlogged, "and was not held")
        rig.conns.first().endWithLoop(ConnEnd.ServerClosed)
        rig.pass(1)
        rig.io.arrive(initial(first), client)
        rig.pass(2)
        assertEquals(1, connectionsOf(rig), "a copy read after the connection ended starts nothing")
        assertEquals(0, retried(rig, client).size)
    }
}
