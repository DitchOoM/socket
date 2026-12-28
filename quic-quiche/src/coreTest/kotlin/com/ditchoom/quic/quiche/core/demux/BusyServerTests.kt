package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.quic.quiche.core.demux.BusyKit.answer
import com.ditchoom.quic.quiche.core.demux.BusyKit.fill
import com.ditchoom.quic.quiche.core.demux.BusyKit.hello
import com.ditchoom.quic.quiche.core.demux.BusyKit.host
import com.ditchoom.quic.quiche.core.demux.BusyKit.host6
import com.ditchoom.quic.quiche.core.demux.BusyKit.initial
import com.ditchoom.quic.quiche.core.demux.BusyKit.retried
import com.ditchoom.quic.quiche.core.life.ConnEnd
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What a server does about unfinished handshakes under the default address validation: nothing while few are begun, a Retry
 * instead of a slot for an Initial without a valid token once a quarter of the bound is, and, from three quarters on, at most an eighth of the slots
 * for one address once three quarters of the bound are taken. The bound is 64 here: busy begins at 16 and ends below 8, an
 * address's share (8) is kept from 48. Virtual time, a
 * stub for quiche, no sockets.
 */
class BusyServerTests {
    /** [count] clients, each from an address of its own, [CHUNK] to a pass: a pass's send batch holds that many replies. */
    private fun flood(
        rig: ServerRig,
        from: Int,
        count: Int,
    ) {
        var sent = 0
        while (sent < count) {
            val chunk = minOf(CHUNK, count - sent)
            repeat(chunk) { rig.io.arrive(initial(dcidOf(0x11, from + sent + it)), host(from + sent + it)) }
            sent += chunk
            rig.pass()
        }
    }

    private companion object {
        const val CHUNK = 32
    }

    private fun initial(dcid: ByteArray) = BusyKit.initial(dcid)

    private fun dcidOf(
        tag: Int,
        n: Int,
    ) = BusyKit.dcid(tag, n)

    @Test
    fun aFloodFromMadeUpAddressesNeverHoldsASlotAndAnHonestClientStillGetsIn() {
        val rig = BusyKit.rig()
        flood(rig, from = 1, count = 300)
        assertEquals(
            16L,
            rig.counts.accepted,
            "a quarter of the bound took no Retry; every other made-up address got one instead of a slot",
        )
        assertEquals(284L, rig.counts.retriesSent)
        assertEquals(0L, rig.counts.droppedAdmission, "nobody is dropped silently: the bound of 64 was never reached")
        val honest = host(9_000)
        hello(rig, honest, seed = 77)
        assertEquals(1, retried(rig, honest).size, "the honest client is told to come back with a token")
        answer(rig, honest)
        assertEquals(17L, rig.counts.accepted, "and with it, it gets in")
        assertEquals(honest, rig.accepted.map { it.peer }.last())
    }

    @Test
    fun aFloodFromOneRealAddressTakesWhatNobodyElseNeedsAndLeavesAQuarter() {
        val rig = BusyKit.rig()
        val attacker = host(1)
        var made = 0
        repeat(4) {
            repeat(30) { rig.io.arrive(initial(dcidOf(0x33, made)), attacker).also { made++ } }
            rig.pass()
            // It answers every Retry it got, as a client that owns its address does.
            retried(rig, attacker).forEach { rig.io.arrive(BusyKit.initial(it.newDcid, it.token), attacker) }
            rig.pass()
        }
        val held = rig.accepted.map { it.peer }.count { it == attacker }
        // The Initial being decided is still counted in the load (it waits in the backlog until its turn), so the 48th is refused.
        assertEquals(47, held, "one address may use every slot up to three quarters of the 64: nobody else needs them, and no more after")
        assertEquals(true, rig.counts.refusedByShare > 0, "the rest were refused for the address's share")
        val honest = host(9_000)
        hello(rig, honest, seed = 5)
        answer(rig, honest)
        assertEquals(honest, rig.accepted.last().peer, "an honest client still finds a slot: it holds none, so its share is not reached")
    }

    @Test
    fun anAddressesShareIsAnIpv4AddressOrAnIpv6Slash64() {
        val rig = BusyKit.rig()
        fill(rig, base = 1, count = 40)
        val net = 0x2001_0db8_0000_0001L
        repeat(30) { n ->
            val client = host6(net, n.toLong() + 1, port = 5000 + n)
            hello(rig, client, seed = 1_000 + n)
            answer(rig, client)
        }
        val inNet = rig.accepted.map { it.peer }.count { it.family == PeerFamily.V6 }
        assertEquals(8, inNet, "thirty hosts of one /64 share an eighth of the slots once 48 of 64 are taken")
    }

    @Test
    fun anEstablishedConnectionIsNotCountedAgainstItsAddress() {
        val stub = RetryingStub()
        val rig = BusyKit.rig(stub = stub)
        fill(rig, base = 1, count = 40)
        val client = host(500)
        repeat(8) { n ->
            hello(rig, client, seed = 100 + n)
            answer(rig, client)
        }
        val before = rig.accepted.map { it.peer }.count { it == client }
        assertEquals(8, before)
        hello(rig, client, seed = 150)
        answer(rig, client)
        assertEquals(8, rig.accepted.map { it.peer }.count { it == client }, "at 48 of 64 the address holding 8 unfinished gets no ninth")
        // The eight finish their handshakes: the address holds none unfinished.
        stub.inner.established = true
        rig.accepted.filter { it.peer == client }.forEach { rig.io.arrive(ServerRig.short(it.scid0, it.scid1), client) }
        rig.pass()
        hello(rig, client, seed = 200)
        answer(rig, client)
        assertEquals(9, rig.accepted.map { it.peer }.count { it == client }, "established connections do not count: a ninth gets in")
    }

    @Test
    fun theEdgesOfAQuarterAndAnEighthHaveNoRoundTripBelowAndNoFlapping() {
        val rig = BusyKit.rig()
        flood(rig, from = 1, count = 15)
        rig.pass(0)
        assertEquals(0L, rig.counts.retriesSent, "15 of 64 is below a quarter: nobody is asked for anything")
        flood(rig, from = 100, count = 1)
        rig.pass(1)
        assertEquals(16L, rig.counts.accepted, "the sixteenth is still taken as it came: the load before it was 15")
        flood(rig, from = 200, count = 1)
        rig.pass(2)
        assertEquals(1L, rig.counts.retriesSent, "at a quarter (16) the next Initial gets a Retry and no slot")
        assertEquals(16L, rig.counts.accepted)
        // Down to 9 unfinished: still busy (an eighth is 8; busy ends below it).
        for (i in 0 until 7) rig.conns[i].endWithLoop(ConnEnd.ServerClosed)
        rig.pass(3)
        flood(rig, from = 300, count = 1)
        rig.pass(4)
        assertEquals(2L, rig.counts.retriesSent, "9 unfinished is above an eighth: still busy, no flapping")
        // Down to 7: calm again.
        for (i in 7 until 9) rig.conns[i].endWithLoop(ConnEnd.ServerClosed)
        rig.pass(5)
        flood(rig, from = 400, count = 1)
        rig.pass(6)
        assertEquals(2L, rig.counts.retriesSent, "below an eighth: calm, an Initial without a token is taken again")
        assertEquals(17L, rig.counts.accepted)
    }

    @Test
    fun aTokenOutlivingItsLifetimeOrReplayedFromAnotherAddressIsNotAnAddress() {
        val rig = BusyKit.rig()
        flood(rig, from = 1, count = 20)
        val client = host(700)
        hello(rig, client, seed = 190)
        val retry = retried(rig, client).single()
        val thief = host(701)
        rig.io.arrive(BusyKit.initial(retry.newDcid, retry.token), thief)
        rig.pass(1)
        assertEquals(16L, rig.counts.accepted, "a token replayed from another address is dropped")
        assertEquals(1L, rig.counts.droppedToken)
        val late = 11L * 1_000_000_000L
        rig.io.arrive(BusyKit.initial(retry.newDcid, retry.token), client)
        rig.pass(late)
        assertEquals(16L, rig.counts.accepted, "a token past its ten seconds is dropped")
        assertEquals(2L, rig.counts.droppedToken)
    }

    @Test
    fun zeroRttThatCameWithAnInitialAnsweredByARetryIsSentAgainWithTheInitialThatHasATokenAndTheyMeetInOneConnection() {
        val rig = BusyKit.rig()
        flood(rig, from = 1, count = 20)
        val client = host(800)
        val first = BusyKit.dcid(0x44, 1)
        rig.io.arrive(BusyKit.initial(first), client)
        rig.io.arrive(BusyKit.zeroRtt(first), client)
        rig.pass()
        assertEquals(1, retried(rig, client).size, "the Initial is answered with a Retry")
        assertEquals(0L, rig.counts.routed, "the 0-RTT that came with it reached no connection: none was started for it")
        val retry = retried(rig, client).single()
        rig.io.arrive(BusyKit.initial(retry.newDcid, retry.token), client)
        rig.io.arrive(BusyKit.zeroRtt(retry.newDcid), client)
        rig.pass()
        assertEquals(client, rig.accepted.last().peer, "with the token the connection starts")
        assertEquals(1L, rig.counts.routed, "and the 0-RTT sent again with it reaches that connection")
    }

    @Test
    fun aResumingClientThatHoldsANewTokenTokenNeedsNoRetryWhileBusyAndOneThatDoesNotIsAskedForOne() {
        val rig = BusyKit.rig(future = FutureTokens.Issued())
        flood(rig, from = 1, count = 20)
        val client = host(900)
        val tokens = (rig.tokens as Tokens.Of).tokens
        val out =
            com.ditchoom.buffer.pool.BufferPool.io
                .allocate(64.bytes)
        val length = tokens.mintFuture(out, rig.clock.at.value, client)
        out.resetForRead()
        val newToken = ByteArray(length) { out.readByte() }
        out.freeNativeMemory()
        rig.io.arrive(BusyKit.initial(BusyKit.dcid(0x55, 1), newToken), client)
        rig.pass()
        assertEquals(0, retried(rig, client).size, "a token from an earlier connection proves the address: no Retry")
        assertEquals(client, rig.accepted.last().peer)
        val stranger = host(901)
        hello(rig, stranger, seed = 2)
        assertEquals(1, retried(rig, stranger).size, "a client with none is asked to prove its address")
    }

    @Test
    fun aClientRefusedForItsAddressesShareGetsInOnceTheOthersOfItsAddressHaveFinishedAndItsTokenIsStillGood() {
        val stub = RetryingStub()
        val rig = BusyKit.rig(stub = stub)
        fill(rig, base = 1, count = 40)
        val crowd = host(500)
        repeat(8) { n ->
            hello(rig, crowd, seed = 300 + n)
            answer(rig, crowd)
        }
        // The ninth of the crowd's address: its Initial came with a token and was refused, at 48 of 64 taken.
        hello(rig, crowd, seed = 399)
        val retry = retried(rig, crowd).last()
        rig.io.arrive(BusyKit.initial(retry.newDcid, retry.token), crowd)
        rig.pass()
        assertEquals(1L, rig.counts.refusedByShare, "refused above the edge")
        // It sends the same Initial again (its timer): nothing changed, nothing is taken.
        rig.io.arrive(BusyKit.initial(retry.newDcid, retry.token), crowd)
        rig.pass()
        assertEquals(2L, rig.counts.refusedByShare)
        // The crowd's eight finish their handshakes.
        stub.inner.established = true
        rig.accepted.filter { it.peer == crowd }.forEach { rig.io.arrive(ServerRig.short(it.scid0, it.scid1), crowd) }
        rig.pass()
        stub.inner.established = false
        // Its next retransmission gets in: the slots its address held are free.
        rig.io.arrive(BusyKit.initial(retry.newDcid, retry.token), crowd)
        rig.pass()
        assertEquals(9, rig.accepted.map { it.peer }.count { it == crowd }, "the refused client is taken once the others finished")
        assertEquals(2L, rig.counts.refusedByShare)
    }

    /** Every Initial one pass reads is answered with its Retry, however many a send batch holds: the batch goes out when it is full. */
    private fun everyInitialOfOnePassIsAnswered(count: Int) {
        val rig = BusyKit.rig(validation = AddressValidation.Retry())
        repeat(count) { n -> rig.io.arrive(initial(dcidOf(0x66, n)), host(n + 1)) }
        // A pass reads a bounded number of datagrams; what it leaves waits for the next one.
        while (rig.io.unread > 0) rig.pass()
        assertEquals(count.toLong(), rig.counts.retriesSent, "a Retry was written for each of the $count Initials")
        assertEquals(0L, rig.counts.repliesDropped, "and none was dropped for want of room in the send batch")
        assertEquals(count, rig.io.sent.count { it.bytes[0] == RetryingStub.RETRY_MARK }, "and each reached the socket")
    }

    @Test
    fun sixtyFiveInitialsReadInOnePassAreAllAnsweredWithARetry() = everyInitialOfOnePassIsAnswered(65)

    @Test
    fun twoHundredInitialsReadInOnePassAreAllAnsweredWithARetry() = everyInitialOfOnePassIsAnswered(200)
}
