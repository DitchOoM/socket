@file:OptIn(ExperimentalSansIoApi::class, EngineApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.http.h3.CapsuleTaken
import com.ditchoom.http.h3.H3Role
import com.ditchoom.http.h3.TrackingBuffers
import com.ditchoom.http.h3.server.QuicPacketIds
import com.ditchoom.http.h3.server.RelayPortsLeft
import com.ditchoom.http.h3.server.RelaySender
import com.ditchoom.http.h3.server.RelaySent
import com.ditchoom.http.h3.server.RelaySocket
import com.ditchoom.http.h3.server.RelayVerdict
import com.ditchoom.http.h3.server.TunnelActivity
import com.ditchoom.http.h3.server.UdpRelayServing
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** What somebody without a login can do to a relay, who writes to its port under as many addresses as he likes and receives at none of them. */
class RelayStrangersTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val clock = HeldClock()
    private val door = SteppedDoor()
    private val heard = mutableListOf<SocketAddress>()
    private val listener =
        object : DeafListener() {
            override fun received(
                sender: RelaySender,
                payload: ReadBuffer,
            ) {
                heard += sender.address
            }
        }

    private fun socket(limits: UdpRelayLimits) = RelaySocket(door, limits, 0, { RelayVerdict.Allowed }, clock, BufferFactory.managed())

    private fun RelaySocket.knock(
        from: SocketAddress,
        bytes: List<Int>,
    ) = door.knock(this, listener, from, wired(bytes))

    private fun RelaySocket.answers(
        to: SocketAddress,
        bytes: List<Int>,
    ): RelaySent = known().firstOrNull { it.address == to }?.let { send(it, wired(bytes)) } ?: RelaySent.Forgotten

    private fun forged(n: Int) = at("8.8.8.8", 2_000 + n)

    /** A forged caller whom a QUIC server answers, as it must, and who writes again without having got the answer. */
    private fun RelaySocket.forgedCall(n: Int) {
        knock(forged(n), longPacket(to = 1, from = 2))
        assertEquals(RelaySent.Sent, answers(forged(n), longPacket(to = 2, from = 3)))
        knock(forged(n), longPacket(to = 1, from = 2))
        clock.time += 20_000_000
    }

    /** Four places, all held by addresses that wrote twice: they must not cost whoever really calls his. */
    @Test
    fun forgedCallersDoNotKeepRealOnesOut() {
        val socket = socket(UdpRelayLimits.Default.withSenders(4))
        repeat(4) { socket.forgedCall(it) }
        socket.knock(BEN, longPacket(to = 8, from = 9))
        assertEquals(BEN, heard.last())
        assertEquals(RelaySent.Sent, socket.answers(BEN, longPacket(to = 9, from = 10)))
    }

    /** Of those alike the one that is silent longest goes, whoever came first: those who never wrote again before those who did. */
    @Test
    fun whoIsSilentLongestGoesFirst() {
        fun after(vararg wroteAgain: Int): List<SocketAddress> {
            val socket = socket(UdpRelayLimits.Default.withSenders(3))
            for (n in 0..2) {
                socket.knock(forged(n), listOf(1))
                clock.time += 1_000
            }
            for (n in wroteAgain) {
                assertEquals(RelaySent.Sent, socket.answers(forged(n), listOf(1)))
                socket.knock(forged(n), listOf(1))
                clock.time += 1_000
            }
            socket.knock(BEN, listOf(1))
            return socket.known().map { it.address }
        }
        assertEquals(listOf(forged(1), forged(2), BEN), after())
        assertEquals(listOf(forged(0), forged(2), BEN), after(0), "1 is the oldest of the two that never wrote again")
        assertEquals(listOf(forged(0), forged(1), BEN), after(2, 0, 1), "all three did, and 2 did so first")
    }

    /** Whoever uses the id the server gave it received that: no flood takes its place, however long it is silent meanwhile. */
    @Test
    fun whoShowedThatItReceivesKeepsItsPlace() {
        for (second in listOf(shortPacket(to = 10), longPacket(to = 10, from = 9))) {
            val socket = socket(UdpRelayLimits.Default.withSenders(4))
            socket.knock(BEN, longPacket(to = 8, from = 9))
            socket.answers(BEN, longPacket(to = 9, from = 10)).let { }
            socket.knock(BEN, second)
            repeat(200) { socket.forgedCall(it) }
            assertEquals(RelaySent.Sent, socket.answers(BEN, shortPacket(to = 9)))
            clock.time += UdpRelayLimits.Default.senderSilence.inWholeNanoseconds
            assertEquals(RelaySent.Forgotten, socket.answers(BEN, shortPacket(to = 9)), "but it is forgotten as the others are")
            // And the place of one that is forgotten, though it had shown it, is free.
            repeat(4) { socket.forgedCall(300 + it) }
            assertEquals(4, socket.size)
        }
    }

    @Test
    fun onlyAnIdTheOtherEndChoseIsAProof() {
        fun chosen(bytes: List<Int>) = QuicPacketIds.chosenIn(wired(bytes))

        val id = chosen(longPacket(to = 1, from = 2))
        assertTrue(id != QuicPacketIds.NONE)
        assertTrue(QuicPacketIds.isTo(id, wired(shortPacket(to = 2))))
        assertTrue(QuicPacketIds.isTo(id, wired(longPacket(to = 2, from = 1))))
        assertFalse(QuicPacketIds.isTo(id, wired(shortPacket(to = 1))))
        assertFalse(QuicPacketIds.isTo(id, wired(longPacket(to = 1, from = 2))))
        assertEquals(QuicPacketIds.NONE, chosen(longPacket(to = 1, from = 2, version = 0)), "a Version Negotiation gives back the caller's")
        assertEquals(QuicPacketIds.NONE, chosen(shortPacket(to = 2)))
        assertEquals(QuicPacketIds.NONE, chosen(listOf(0xC0, 0, 0, 0, 1, 0, 4, 1, 2, 3, 4, 5, 6, 7, 8, 9)), "too short to be a proof")
        // Cut anywhere, it is no proof and no failure.
        for (cut in 0..22) assertEquals(QuicPacketIds.NONE, chosen(longPacket(to = 1, from = 2).take(cut)), "$cut")
        for (cut in 0..13) assertFalse(QuicPacketIds.isTo(id, wired(longPacket(to = 2, from = 1).take(cut))), "$cut")
        for (cut in 0..8) assertFalse(QuicPacketIds.isTo(id, wired(shortPacket(to = 2).take(cut))), "$cut")
        assertFalse(QuicPacketIds.isTo(QuicPacketIds.NONE, wired(List(30) { 0 })))
    }

    /** The proxy's check of one new address takes its time, or asks a network: those it knows are heard meanwhile. */
    @Test
    fun aSlowCheckHoldsUpNobodyElse() =
        recordedTest {
            val scripted = ScriptedDoor()
            val answer = CompletableDeferred<RelayVerdict>()
            val socket =
                RelaySocket(
                    scripted,
                    UdpRelayLimits.Default,
                    0,
                    { if (it == CARL) answer.await() else RelayVerdict.Allowed },
                    clock,
                    BufferFactory.managed(),
                )
            val receiving = launch { socket.receive(listener).let { } }
            val judging = launch { socket.judges(listener) }
            scripted.arrive(BEN, listOf(1))
            runCurrent()
            repeat(40) { scripted.arrive(CARL, listOf(1)) }
            scripted.arrive(BEN, listOf(2))
            runCurrent()
            assertEquals(listOf(BEN, BEN), heard)
            assertEquals(24, socket.refused, "sixteen wait and no more")
            answer.complete(RelayVerdict.Allowed).let { }
            runCurrent()
            assertEquals(List(2) { BEN } + List(16) { CARL }, heard)
            receiving.cancel()
            judging.cancel()
        }

    /** The relay ends while somebody new is judged and others wait for it: what they wrote is given back. */
    @Test
    fun theWordsOfWhomNobodyJudgedAreGivenBack() =
        recordedTest {
            val scripted = ScriptedDoor()
            val memory = TrackingBuffers(BufferFactory.managed())
            val socket = RelaySocket(scripted, UdpRelayLimits.Default, 0, { awaitCancellation() }, clock, memory)
            val receiving = launch { socket.receive(listener).let { } }
            val judging = launch { socket.judges(listener) }
            for (from in listOf(BEN, CARL, DORA)) scripted.arrive(from, listOf(1))
            runCurrent()
            receiving.cancel()
            judging.cancel()
            runCurrent()
            assertEquals(3, memory.live.size)
            socket.over()
            assertEquals(0, memory.live.size)
        }

    /** A context stands for an address: its sender was forgotten and met again in the moment the client's offer was heard. */
    @Test
    fun aContextOutlivesTheMemoryOfItsSender() {
        val socket = socket(UdpRelayLimits.Default)
        val contexts = RelayContexts<RelaySender>(H3Role.Server, 0, 8)
        val gate = TunnelRateGate(UdpTunnelRate.Unlimited)
        val rates = TunnelRates(gate, gate, gate, clock).OfRelay(UdpTunnelRate.Unlimited)
        val toSenders = UdpRelayServing.ToSenders(socket, contexts, rates, TunnelActivity(clock))
        socket.knock(BEN, listOf(1))
        val old = socket.known().single()
        clock.time += UdpRelayLimits.Default.senderSilence.inWholeNanoseconds
        socket.forgetSilent(clock.time, listener)
        socket.knock(BEN, listOf(1))
        contexts.heard(RelayCapsule.Assign(id = 4, meaning = ContextMeaning.One(BEN))) { Met.Known(old) }.let { }
        assertSame(PayloadTaken.Taken, toSenders.take(wired(listOf(4, 1))))
        clock.time += UdpRelayLimits.Default.senderSilence.inWholeNanoseconds
        assertSame(PayloadTaken.Dropped, toSenders.take(wired(listOf(4, 1))), "nobody is at that address any more")
        assertEquals(1, toSenders.strangers)
    }

    /** Somebody new has its place: whatever is for it is for nobody, and the client is told, so that no context goes on standing for it. */
    @Test
    fun whoeverLostItsPlaceIsForgottenAndTold() {
        val told = mutableListOf<SocketAddress>()
        val telling =
            object : DeafListener() {
                override fun forgotten(sender: RelaySender) {
                    told += sender.address
                }
            }
        val socket = socket(UdpRelayLimits.Default.withSenders(1))
        door.knock(socket, telling, BEN, words(1))
        val ben = socket.known().single()
        door.knock(socket, telling, DORA, words(1))
        assertEquals(listOf(BEN), told)
        // Not "over its allowance", which one that writes again would lift: this one is over for good.
        assertEquals(RelaySent.Forgotten, socket.send(ben, words(1)))
        assertEquals(listOf(DORA), socket.known().map { it.address })
    }

    /** The sender is forgotten between the look at whom a context is for and the context's opening, so whoever forgot it closed none. */
    @Test
    fun aContextForWhoIsForgottenThatVeryMomentIsClosedAgain() {
        val contexts = RelayContexts<RelayPeer>(H3Role.Server, 0, 8)
        val looks = ArrayDeque(listOf(Met.Known(RelayPeer(BEN, 0)), Met.Nobody))
        val form =
            object : RelayForm<RelayPeer>(contexts) {
                override fun meet(address: SocketAddress): Met<RelayPeer> = looks.removeFirst()

                override fun named(
                    hi: Long,
                    lo: Long,
                    port: Int,
                    datagram: ReadBuffer,
                    at: Int,
                ) = PayloadTaken.Dropped

                override fun payload(
                    peer: RelayPeer,
                    payload: ReadBuffer,
                ) = PayloadTaken.Dropped

                override fun anyoneClosed(): CapsuleTaken<TunnelOver> = CapsuleTaken.GoOn

                override fun over() = Unit
            }
        assertSame<CapsuleTaken<TunnelOver>>(CapsuleTaken.GoOn, form.held(wired(assign(4, BEN))))
        assertEquals(0, contexts.size)
        assertEquals(listOf<RelayCapsule>(RelayCapsule.Ack(id = 4), RelayCapsule.Close(id = 4)), contexts.unsaidNow())
    }

    /** All senders fall silent at once while the client reads nothing: that is not the client's doing, and its relay stays. */
    @Test
    fun manySilentSendersDoNotCostTheClientItsRelay() {
        val contexts = RelayContexts<RelayPeer>(H3Role.Server, 0, 64)
        contexts.heard(RelayCapsule.Assign(id = 2, meaning = ContextMeaning.EachNamesIts)) { Met.Nobody }.let { }
        val all = List(64) { RelayPeer(forged(it), 0) }
        for ((i, peer) in all.withIndex()) {
            assertSame(Heard.Fine, contexts.offer(peer))
            // The client reads what the first two dozen came to, and nothing after.
            if (i < 24) while (contexts.takeUnsaid({ true }, { false })) Unit
        }
        for (peer in all) assertSame(Heard.Fine, contexts.forget(peer), "${peer.address}")
    }

    @Test
    fun aPortRestsForAsLongAsItIsTold() {
        val left = RelayPortsLeft()
        val port = BEN.port
        assertFalse(left.rests(port, 5))
        left.leave(port, now = 5, nanos = 10)
        assertTrue(left.rests(port, 14))
        assertFalse(left.rests(CARL.port, 14))
        assertFalse(left.rests(port, 15))
    }

    /** What goes to an IPv6 address costs it larger headers: three times what came is counted with the same ones. */
    @Test
    fun threeTimesIsThreeTimesOverIpv6Too() {
        val socket = socket(UdpRelayLimits.Default)
        socket.knock(CARL, List(52) { 1 })
        val went = generateSequence { socket.answers(CARL, emptyList()) }.takeWhile { it == RelaySent.Sent }.count()
        assertEquals(3 * (52 + 48) / 48, went)
    }
}
