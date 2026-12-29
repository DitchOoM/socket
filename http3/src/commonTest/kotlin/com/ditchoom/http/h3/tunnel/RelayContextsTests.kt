@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.SocketAddress
import com.ditchoom.http.h3.H3Role
import com.ditchoom.http.h3.UdpRelayCapsuleFault
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.testkit.orders.Effort
import com.ditchoom.sansio.testkit.orders.EventSource
import com.ditchoom.sansio.testkit.orders.ReadyEvent
import com.ditchoom.sansio.testkit.orders.everyOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The Context IDs of a relay at each end (draft-ietf-masque-connect-udp-listen-16 section 3): who may open which, and what both hold in the end. */
class RelayContextsTests {
    private fun contexts(
        role: H3Role,
        most: Int = 8,
    ) = RelayContexts<RelayPeer>(role, 0, most)

    private fun peer(address: SocketAddress) = RelayPeer(address, 0)

    private fun RelayContexts<RelayPeer>.hears(
        capsule: RelayCapsule,
        meet: (SocketAddress) -> Met<RelayPeer> = { Met.Known(peer(it)) },
    ) = heard(capsule, meet)

    private fun RelayContexts<RelayPeer>.unsaid(): List<RelayCapsule> =
        buildList {
            while (takeUnsaid({ add(it) }, { false })) Unit
        }

    private fun forOne(
        id: Long,
        address: SocketAddress,
    ) = RelayCapsule.Assign(id = id, meaning = ContextMeaning.One(address))

    private fun forAnyone(id: Long) = RelayCapsule.Assign(id = id, meaning = ContextMeaning.EachNamesIts)

    private fun faultOf(heard: Heard<RelayPeer>) = assertIs<Heard.Malformed>(heard).fault

    @Test
    fun aProxyKeepsWhatAClientMayOpenAndSaysSo() {
        val proxy = contexts(H3Role.Server)
        assertTrue(!proxy.takesAnyone)
        assertSame(Heard.Fine, proxy.hears(forAnyone(2)))
        assertTrue(proxy.takesAnyone)
        assertSame(Heard.Fine, proxy.hears(forOne(4, BEN)))
        assertEquals(listOf<RelayCapsule>(RelayCapsule.Ack(id = 2), RelayCapsule.Ack(id = 4)), proxy.unsaid())
        assertEquals(BEN, proxy.of(4, { it.address }, { null }, { null }))
    }

    @Test
    fun everyRuleOfTheDraftHasItsFault() {
        val proxy = contexts(H3Role.Server)
        proxy.hears(forAnyone(2))
        proxy.hears(forOne(4, BEN))
        assertEquals(UdpRelayCapsuleFault.ContextZero, faultOf(proxy.hears(forOne(0, CARL))))
        assertEquals(UdpRelayCapsuleFault.ContextZero, faultOf(proxy.hears(RelayCapsule.Close(id = 0))))
        assertEquals(UdpRelayCapsuleFault.WrongEnd, faultOf(proxy.hears(forOne(3, CARL))))
        assertEquals(UdpRelayCapsuleFault.Repeated, faultOf(proxy.hears(forOne(4, CARL))))
        assertEquals(UdpRelayCapsuleFault.SecondUncompressed, faultOf(proxy.hears(forAnyone(6))))
        assertEquals(UdpRelayCapsuleFault.AddressTaken, faultOf(proxy.hears(forOne(6, BEN))))
        assertEquals(UdpRelayCapsuleFault.AckNeverAsked, faultOf(proxy.hears(RelayCapsule.Ack(id = 1))))
        assertEquals(UdpRelayCapsuleFault.AckNeverAsked, faultOf(proxy.hears(RelayCapsule.Ack(id = 4))))
        assertEquals(UdpRelayCapsuleFault.UncompressedByProxy, faultOf(contexts(H3Role.Client).hears(forAnyone(1))))
        assertIs<Heard.Closed<RelayPeer>>(proxy.hears(RelayCapsule.Close(id = 4)))
        assertEquals(UdpRelayCapsuleFault.Repeated, faultOf(proxy.hears(forOne(4, CARL))), "nor may one that is over come again")
        assertSame(Heard.Fine, proxy.hears(RelayCapsule.Close(id = 4)), "a close crossed another")
    }

    @Test
    fun aClientMayOpenTheOneForAnyoneAgainOnceItIsClosed() {
        val proxy = contexts(H3Role.Server)
        proxy.hears(forAnyone(2))
        proxy.hears(RelayCapsule.Close(id = 2))
        assertTrue(!proxy.takesAnyone)
        proxy.unsaid()
        proxy.offer(peer(BEN))
        assertEquals(emptyList(), proxy.unsaid(), "a proxy opens none while the client takes nobody new")
        assertSame(Heard.Fine, proxy.hears(forAnyone(4)))
        assertTrue(proxy.takesAnyone)
    }

    @Test
    fun whoIsNobodyAndWhoIsOneTooManyIsRefused() {
        val proxy = contexts(H3Role.Server, most = 1)
        proxy.hears(forOne(2, BEN)) { Met.Nobody }
        proxy.hears(forOne(4, BEN))
        proxy.hears(forOne(6, CARL))
        assertEquals(
            listOf(RelayCapsule.Close(id = 2), RelayCapsule.Ack(id = 4), RelayCapsule.Close(id = 6)),
            proxy.unsaid(),
        )
        assertEquals(1, proxy.size)
        proxy.offer(peer(CARL))
        assertEquals(1, proxy.size)
    }

    /** Both offered one for the same address: the proxy's goes, whichever end notices (section 3.1). */
    @Test
    fun ofTwoForOneAddressTheClientsStays() {
        val proxy = contexts(H3Role.Server)
        proxy.hears(forAnyone(2))
        proxy.offer(peer(BEN))
        proxy.unsaid()
        proxy.hears(forOne(4, BEN))
        assertEquals(listOf<RelayCapsule>(RelayCapsule.Close(id = 1), RelayCapsule.Ack(id = 4)), proxy.unsaid())

        val client = contexts(H3Role.Client)
        client.openForAnyone()
        client.offer(peer(BEN))
        client.unsaid()
        client.hears(forOne(1, BEN))
        assertEquals(listOf<RelayCapsule>(RelayCapsule.Close(id = 1)), client.unsaid())
        assertEquals(BEN, client.of(4, { it.address }, { null }, { null }))
    }

    /** Section 9: past the bound nothing more is kept for a peer that does not read. */
    @Test
    fun aPeerThatReadsNothingIsGivenUp() {
        val proxy = contexts(H3Role.Server)
        repeat(proxy.mostUnsaid) { assertSame(Heard.Fine, proxy.hears(forOne(2L * it + 2, BEN)) { Met.Nobody }) }
        assertSame(Heard.Unread, proxy.hears(forOne(1_000, BEN)) { Met.Nobody })
        assertEquals(proxy.mostUnsaid, proxy.unsaid().size)
    }

    /** A context of its own is used once the peer agreed: a datagram may overtake the offer. */
    @Test
    fun aPayloadGoesTheWayThatArrives() {
        val client = contexts(H3Role.Client)
        val ben = peer(BEN)
        assertEquals("none", client.wayTo(ben, { "a way" }, { "none" }))
        client.openForAnyone()
        val naming = client.wayTo(ben, { it }, { error("no way") })
        assertSame(ben.naming(2), naming)
        client.offer(ben)
        assertSame(naming, client.wayTo(ben, { it }, { error("no way") }))
        client.hears(RelayCapsule.Ack(id = 4))
        assertTrue(client.wayTo(ben, { it }, { error("no way") }) !== naming)
        assertSame(naming, client.wayTo(peer(BEN).also { it.naming(2) }, { naming }, { error("no way") }))
        client.hears(RelayCapsule.Close(id = 4))
        assertSame(naming, client.wayTo(ben, { it }, { error("no way") }))
    }

    /**
     * Both ends offer, the proxy forgets the sender and meets it again, and every capsule takes its time: nobody is ever told it broke a rule, no
     * address has two contexts at one end, and once everything arrived both ends hold the same.
     */
    @Test
    fun bothEndsHoldTheSameInTheEndWhateverCrosses() {
        val run =
            everyOrder(Effort.Default.withRuns(60_000)) {
                val client = contexts(H3Role.Client)
                val proxy = contexts(H3Role.Server)
                client.openForAnyone()
                proxy.hears(client.unsaid().single())
                client.hears(proxy.unsaid().single())
                val known = mutableSetOf(BEN)
                var broken = "nothing"

                fun meet(address: SocketAddress): Met<RelayPeer> = if (address in known) Met.Known(peer(address)) else Met.Nobody

                fun check(heard: Heard<RelayPeer>) {
                    if (heard is Heard.Malformed) broken = "${heard.fault}"
                }

                may("the client offers one") { client.offer(peer(BEN)).let { } }
                may("the client offers one again") { client.offer(peer(BEN)).let { } }
                may("the proxy offers one", whenever = { BEN in known }) { proxy.offer(peer(BEN)).let { } }
                may("the proxy forgets", whenever = { BEN in known }) {
                    known -= BEN
                    proxy.forget(peer(BEN)).let { }
                }
                may("the sender writes again", whenever = { BEN !in known }) { known += BEN }
                events(
                    EventSource {
                        buildList {
                            if (client.unsaidNow().isNotEmpty()) {
                                add(ReadyEvent("the proxy reads") { client.takeUnsaid({ check(proxy.heard(it, ::meet)) }, {}) })
                            }
                            if (proxy.unsaidNow().isNotEmpty()) {
                                add(ReadyEvent("the client reads") { proxy.takeUnsaid({ check(client.hears(it)) }, {}) })
                            }
                        }
                    },
                )
                always("no rule is broken") { broken == "nothing" }
                always("one context an address") { client.size <= 2 && proxy.size <= 2 }
                inTheEnd("both hold the same") {
                    client.openNow().map { it.id }.sorted() == proxy.openNow().map { it.id }.sorted() &&
                        client.openNow().all { it.standing == ContextStanding.Agreed } &&
                        proxy.openNow().all { it.standing == ContextStanding.Agreed }
                }
            }
        println("[relay contexts] $run")
        run.assertComplete()
    }
}
