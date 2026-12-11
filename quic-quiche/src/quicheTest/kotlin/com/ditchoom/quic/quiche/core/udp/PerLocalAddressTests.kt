package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.SocketRefusal
import com.ditchoom.transport.loop.Nanos
import com.ditchoom.transport.loop.Span
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * [PerLocalAddress] on a virtual clock, no sockets: what arm A's C did by itself (`qn_group_admit`), each case pinned
 * where only a live server exercised it before.
 */
class PerLocalAddressTests {
    private val second = 1_000_000_000L
    private val bounds = SocketBounds(members = 2, paths = 0, linger = Span(3 * second), idle = Span(30 * second), retry = Span(second))
    private val client = PathKey(6, 50_000, 0x2001_0db8_0000_0000L, 9L)
    private val a = PathKey(6, 4433, 0x2001_0db8_0000_0000L, 1L)
    private val b = PathKey(6, 4433, 0x2001_0db8_0000_0000L, 2L)
    private val c = PathKey(4, 4433, 0L, 0x0a00_0001L)
    private val linkLocal = PathKey(6, 4433, -0x0180_0000_0000_0000L, 7L) // fe80::7
    private val gone = HashSet<PathKey>()
    private val host = HostAddresses { if (it in gone) HostHas.Gone else HostHas.Has }

    private fun at(t: Long) = Nanos(t)

    private fun PerLocalAddress.hears(
        address: PathKey,
        now: Long,
        on: SocketScope = SocketScope.Wildcard,
    ) = arrived(on, ArrivedOn.At(address), client, at(now))

    private fun PerLocalAddress.opens(
        address: PathKey,
        ticket: SocketTicket,
        now: Long,
    ) {
        val open = assertIs<PlannerAsk.Open>(next(at(now)))
        assertEquals(address, assertIs<SocketScope.Local>(open.scope).address)
        assertEquals(SocketTicket.FIRST, open.parent, "a member's datagrams arrive on the listener until it opens")
        answered(open, PlannerAnswer.Opened(ticket), at(now))
    }

    @Test
    fun theFirstDatagramOnTheWildcardToAnAddressAsksForAMemberOnce() {
        val planner = PerLocalAddress(bounds, host)
        planner.hears(a, 0)
        planner.hears(a, 1) // the rest of the run, before the serve phase opens it
        planner.opens(a, SocketTicket.of(1, 0), 2)
        assertIs<PlannerAsk.Nothing>(planner.next(at(2)))
        planner.hears(a, 3) // a straggler the wildcard read after the member opened
        assertIs<PlannerAsk.Nothing>(planner.next(at(3)), "an address with a member asks nothing")
        assertEquals(1, planner.size)
    }

    @Test
    fun aDatagramOnAMemberOrAnUnreportedAddressAsksNothing() {
        val planner = PerLocalAddress(bounds, host)
        planner.hears(a, 0, on = SocketScope.Local(a))
        planner.arrived(SocketScope.Wildcard, ArrivedOn.Unreported, client, at(0))
        planner.hears(PathKey(6, 4433, 0L, 0L), 0)
        assertIs<PlannerAsk.Nothing>(planner.next(at(0)))
    }

    @Test
    fun aLinkLocalAddressIsUnscopedAndNeverAsked() {
        val planner = PerLocalAddress(bounds, host)
        planner.hears(linkLocal, 0)
        planner.hears(linkLocal, 5 * second)
        assertIs<PlannerAsk.Nothing>(planner.next(at(5 * second)))
        assertEquals(2, planner.refusals.unscoped)
    }

    @Test
    fun aPlatformRefusalHoldsEveryAddressOffForTheRetrySpanOnTheVirtualClock() {
        val planner = PerLocalAddress(bounds, host)
        planner.hears(a, 0)
        val open = assertIs<PlannerAsk.Open>(planner.next(at(0)))
        planner.answered(open, PlannerAnswer.Refused(OpenRefused.ByPlatform(SocketRefusal.EAddrInUse)), at(0))
        assertEquals(1, planner.refusals.byPlatform)

        planner.hears(a, second - 1)
        planner.hears(b, second - 1)
        assertIs<PlannerAsk.Nothing>(planner.next(at(second - 1)), "inside the retry span no member is asked")
        assertEquals(2, planner.refusals.backoff)

        planner.hears(b, second)
        planner.opens(b, SocketTicket.of(1, 0), second)
    }

    @Test
    fun aFullSetRetiresTheMembersWhoseAddressesWentAwayThenOpens() {
        val planner = PerLocalAddress(bounds, host)
        planner.hears(a, 0)
        planner.opens(a, SocketTicket.of(1, 0), 0)
        planner.hears(b, 0)
        planner.opens(b, SocketTicket.of(2, 0), 0)

        gone.add(a)
        planner.hears(c, 1)
        val retire = assertIs<PlannerAsk.Retire>(planner.next(at(1)))
        assertEquals(SocketTicket.of(1, 0), retire.ticket)
        assertSame(Retired.AddressGone, retire.why)
        planner.answered(retire, PlannerAnswer.Left, at(1))
        planner.opens(c, SocketTicket.of(1, 1), 1)
        assertEquals(2, planner.size)
    }

    @Test
    fun aFullSetWithEveryAddressStillHeldRefusesAndBacksOff() {
        val planner = PerLocalAddress(bounds, host)
        planner.hears(a, 0)
        planner.opens(a, SocketTicket.of(1, 0), 0)
        planner.hears(b, 0)
        planner.opens(b, SocketTicket.of(2, 0), 0)

        planner.hears(c, 1)
        assertIs<PlannerAsk.Nothing>(planner.next(at(1)))
        assertEquals(1, planner.refusals.setFull)
        planner.hears(c, 2)
        assertEquals(1, planner.refusals.backoff, "a full set is asked again only after the retry span")
    }

    @Test
    fun aSetRefusedOpenIsRetriedAfterTheSpan() {
        val planner = PerLocalAddress(bounds, host)
        planner.hears(a, 0)
        val open = assertIs<PlannerAsk.Open>(planner.next(at(0)))
        planner.answered(open, PlannerAnswer.Refused(OpenRefused.SetFull), at(0))
        planner.hears(a, second)
        planner.opens(a, SocketTicket.of(1, 0), second)
    }
}
