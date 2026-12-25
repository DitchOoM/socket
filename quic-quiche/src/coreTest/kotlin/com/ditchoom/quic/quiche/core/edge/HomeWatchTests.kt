package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.IpAddress
import com.ditchoom.network.LinkAddresses
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.asLinkAddress
import com.ditchoom.quic.MigrationPolicy
import com.ditchoom.quic.quiche.RouteProbeFailure
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.core.conn.Carried
import com.ditchoom.quic.quiche.core.testing.pathKeyOf
import com.ditchoom.quic.quiche.core.testing.testPinHandle
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The 2026-11-16 Pixel walk, read reading by reading: Wi-Fi off for 10 s, back as a new Android network (handle
 * 518801772557 then 523096739853), first unvalidated with only the v4 address, then validated with a new v6 privacy
 * address. Addresses are documentation ranges. Where the socket is, each reading is handed as the loop publishes it.
 */
class HomeWatchTests {
    private val before = NetworkId.Link(NetworkKind.Wifi, 518_801_772_557L)
    private val after = NetworkId.Link(NetworkKind.Wifi, 523_096_739_853L)
    private val noRoute = RouteSource.Unresolved(RouteProbeFailure.SourceAddressUnknown)

    @Test
    fun theSameV4AddressOnANewNetworkIsARehomeUntilTheLoopSaysTheSocketIsThere() {
        val watch = HomeWatch(OnMove.Stay)
        assertEquals(HomeStep.Gone, watch.offline())
        assertEquals(HomeStep.Rehome, watch.up(after, RouteSource.Resolved("192.0.2.10"), carried("192.0.2.10", before)), "unvalidated")
        assertEquals(HomeStep.Stay, watch.up(after, RouteSource.Resolved("192.0.2.10"), carried("192.0.2.10", after)), "reopened there")
    }

    @Test
    fun aV6NetworkBackWithoutItsAddressWaitsAndThenWithANewPrivacyAddressIsToldAsMovedAndEveryLaterReadingStillCounts() {
        val watch = HomeWatch(OnMove.Stay)
        val home = carried("2001:db8::3eed", before)
        assertEquals(HomeStep.Gone, watch.offline())
        assertEquals(HomeStep.Stay, watch.up(after, noRoute, home), "unvalidated, only link-local: still no route")
        assertEquals(HomeStep.Moved, watch.up(after, RouteSource.Resolved("2001:db8::cc30"), home), "validated, new address")
        // The report is a hint and ends nothing: the connection is told each change after it, and the address back is usable.
        assertEquals(HomeStep.Gone, watch.offline(), "a moved connection is told the network went again")
        assertEquals(HomeStep.Usable, watch.up(before, RouteSource.Resolved("2001:db8::3eed"), home), "its own address is back")
    }

    @Test
    fun anAddressThatArrivesLateOnTheNewNetworkStillReopensTheSocket() {
        val watch = HomeWatch(OnMove.Stay)
        val home = carried("192.0.2.10", before)
        watch.offline()
        assertEquals(HomeStep.Stay, watch.up(after, noRoute, home))
        assertEquals(HomeStep.Rehome, watch.up(after, RouteSource.Resolved("192.0.2.10"), home))
    }

    @Test
    fun theSameNetworkBackWithTheSameAddressSendsAtOnceWithoutReopening() {
        val watch = HomeWatch(OnMove.Stay)
        val home = carried("192.0.2.10", before)
        watch.offline()
        assertEquals(HomeStep.Usable, watch.up(before, RouteSource.Resolved("192.0.2.10"), home))
        assertEquals(HomeStep.Stay, watch.up(before, RouteSource.Resolved("192.0.2.10"), home))
    }

    /** A socket on no named network claims the first one named, which the loop takes without a reopen. */
    @Test
    fun aSocketOnNoNamedNetworkClaimsTheFirstOneNamed() {
        val watch = HomeWatch(OnMove.Stay)
        assertEquals(HomeStep.Claim, watch.up(before, RouteSource.Resolved("192.0.2.10"), carried("192.0.2.10", NetworkId.Unidentified)))
        assertEquals(HomeStep.Stay, watch.up(before, RouteSource.Resolved("192.0.2.10"), carried("192.0.2.10", before)))
        assertEquals(HomeStep.Rehome, watch.up(after, RouteSource.Resolved("192.0.2.10"), carried("192.0.2.10", before)))
    }

    @Test
    fun aV6NetworkBackWithANewPrivacyAddressMigratesThereAndThatAddressIsHomeOnceTheLoopCarriesThere() {
        val watch = HomeWatch(OnMove.Migrate)
        val home = carried("2001:db8::3eed", before)
        assertEquals(HomeStep.Gone, watch.offline())
        assertEquals(HomeStep.Stay, watch.up(after, noRoute, home), "unvalidated, only link-local: still no route")
        val fromNew = RouteSource.Resolved("2001:db8::cc30")
        assertEquals(HomeStep.Migrate, watch.up(after, fromNew, home), "validated, new address")
        assertEquals("2001:db8::cc30", towardOf(fromNew, home))
        val moved = carried("2001:db8::cc30", after, ticket = 2)
        assertEquals(HomeStep.Gone, watch.up(after, noRoute, moved), "the route flickers away")
        assertEquals(HomeStep.Usable, watch.up(after, fromNew, moved), "and back: already there")
    }

    @Test
    fun wifiToCellularAndBackMigratesEachWay() {
        val cellular = NetworkId.Link(NetworkKind.Cellular, 1L)
        val watch = HomeWatch(OnMove.Migrate)
        assertEquals(HomeStep.Migrate, watch.up(cellular, RouteSource.Resolved("198.51.100.7"), carried("192.0.2.10", before)))
        val onCellular = carried("198.51.100.7", cellular, ticket = 2)
        assertEquals(HomeStep.Stay, watch.up(cellular, RouteSource.Resolved("198.51.100.7"), onCellular))
        assertEquals(
            HomeStep.Migrate,
            watch.up(before, RouteSource.Resolved("192.0.2.10"), onCellular),
            "Wi-Fi back: its address is new again",
        )
        assertEquals(HomeStep.Stay, watch.up(before, RouteSource.Resolved("192.0.2.10"), carried("192.0.2.10", before, ticket = 3)))
    }

    /** Two spellings of one address are one address: a dual-stack socket reports IPv4 as IPv4-mapped IPv6. */
    @Test
    fun anIpv4MappedRouteSourceIsTheIpv4AddressTheSocketCarriesOn() {
        val cellular = NetworkId.Link(NetworkKind.Cellular, 1L)
        val watch = HomeWatch(OnMove.Migrate)
        val onCellular = carried("198.51.100.7", cellular)
        assertEquals(HomeStep.Stay, watch.up(cellular, RouteSource.Resolved("::ffff:198.51.100.7"), onCellular), "the same address")
        assertEquals(HomeStep.Migrate, watch.up(cellular, RouteSource.Resolved("::ffff:198.51.100.8"), onCellular), "another address")
    }

    /** The route leaves from the socket's own address, on the socket's own network, while the monitor names another: a tunnel that leaves the peer out. */
    @Test
    fun aSocketWhoseOwnNetworkHasItsAddressStaysWhateverNetworkIsNamed() {
        val watch = HomeWatch(OnMove.Migrate)
        val home = carried("192.0.2.10", before)
        val route = RouteSource.Resolved("192.0.2.10")
        val split = linksOf(before to "192.0.2.10", tunnel to "198.51.100.7")
        assertEquals(HomeStep.Stay, watch.up(tunnel, route, home, split))
        assertEquals(
            HomeStep.Rehome,
            watch.up(tunnel, route, home, linksOf(before to "192.0.2.10", tunnel to "192.0.2.10")),
            "both have it",
        )
        assertEquals(HomeStep.Rehome, watch.up(after, route, home, linksOf(after to "192.0.2.10")), "its own network is gone")
    }

    @Test
    fun aTunnelWhoseTransportsAreFilledInIsTheNetworkTheSocketIsOn() {
        val named = NetworkId.Link(NetworkKind.Vpn(setOf(NetworkKind.Wifi)), 9L)
        assertEquals(HomeStep.Stay, HomeWatch(OnMove.Migrate).up(named, RouteSource.Resolved("192.0.2.10"), carried("192.0.2.10", tunnel)))
    }

    /** The route came back to the first socket, and the move asked before that lands all the same: the new socket is judged, and leaves again. */
    @Test
    fun aSocketThatLandsAfterTheRouteCameBackIsJudgedAndOneThatWasStillWantedIsNot() {
        val home = carried("192.0.2.10", before)
        val landed = carried("198.51.100.7", after, ticket = 2)
        val back = RouteSource.Resolved("192.0.2.10")
        val away = RouteSource.Resolved("198.51.100.7")
        val watch = HomeWatch(OnMove.Migrate)
        assertEquals(HomeStep.Migrate, watch.up(after, away, home))
        assertEquals(HomeStep.Stay, watch.up(before, back, home))
        assertEquals(true, watch.unjudged(landed))
        assertEquals(HomeStep.Migrate, watch.landed(before, back, landed, LinkAddresses.NotReported))

        val wanted = HomeWatch(OnMove.Migrate)
        assertEquals(HomeStep.Migrate, wanted.up(after, away, home))
        assertEquals(HomeStep.Stay, wanted.landed(after, away, landed, LinkAddresses.NotReported))
        assertEquals(false, wanted.unjudged(landed), "judged once")
    }

    /** A silent path's fresh port lands with no network's name. The loop records it, and the connection hears no news, which would restart its ladder. */
    @Test
    fun aSocketThatLandsNamelessOnTheRouteIsNamedWithNoNewsUnlessTheConnectionWasToldTheNetworkWent() {
        val route = RouteSource.Resolved("192.0.2.10")
        val landed = carried("192.0.2.10", NetworkId.Unidentified, ticket = 2)
        assertEquals(HomeStep.Name, HomeWatch(OnMove.Migrate).landed(before, route, landed, LinkAddresses.NotReported))
        val gone = HomeWatch(OnMove.Migrate)
        assertEquals(HomeStep.Gone, gone.up(before, noRoute, carried("192.0.2.10", before)))
        assertEquals(HomeStep.Claim, gone.landed(before, route, landed, LinkAddresses.NotReported))
    }

    /**
     * The platform picks the route's source, so no address says which network the route leaves from: a network named beside the socket's own,
     * both with an address, is the route, and the socket is reopened on it. (An address the socket's network holds is evidence only where the
     * route's own source is known.)
     */
    @Test
    fun whereThePlatformPicksTheSourceANetworkNamedBesideTheSocketsOwnIsTheRoute() {
        val cell = NetworkId.Link(NetworkKind.Cellular, 2L)
        val links = linksOf(before to "192.0.2.10", cell to "198.51.100.7")
        val home = carried("192.0.2.10", before)
        assertEquals(HomeStep.Rehome, HomeWatch(OnMove.Migrate).up(cell, RouteSource.PlatformAssigned, home, links))
        assertEquals(
            HomeStep.Stay,
            HomeWatch(OnMove.Migrate).up(cell, RouteSource.Resolved("192.0.2.10"), home, links),
            "a known source is the evidence",
        )
    }

    /** Two networks hold the socket's address, the named one is not the socket's: the socket is reopened on the one named, whichever order they are reported in. */
    @Test
    fun aRehomeNamesTheNetworkThatHoldsTheAddressTheNamedOneIfItDoesElseTheOnlyHolderElseTheNamedOne() {
        val cell = NetworkId.Link(NetworkKind.Cellular, 2L)
        val other = NetworkId.Link(NetworkKind.Wifi, 7L)
        val host = "192.0.2.10"
        assertEquals(cell, holderOf(host, linksOf(before to host, cell to host), cell), "the named one holds it")
        assertEquals(other, holderOf(host, linksOf(other to host), cell), "only another holds it")
        assertEquals(cell, holderOf(host, linksOf(before to host, other to host), cell), "two hold it, neither is named")
        assertEquals(cell, holderOf(host, LinkAddresses.NotReported, cell), "no addresses reported")
    }

    /**
     * The way back off the standby link was asked: the socket that lands for it is the move under way, not a reading to be judged. The route's
     * source read at the landing may differ from the one it was asked toward (an address renewed with no report), and no second move is
     * made for that: the next reading names it.
     */
    @Test
    fun aSocketThatLandsForTheWayBackOffTheStandbyLinkIsNotJudgedAsAReadingIs() {
        val cell = NetworkId.Link(NetworkKind.Cellular, 2L)
        val onStandby = Carried(SocketTicket(2), pathKeyOf("198.51.100.7", 0), cell, SocketPin.Network(cell, testPinHandle()))
        val landed = carried("192.0.2.10", before, ticket = 3)
        val renewed = RouteSource.Resolved("203.0.113.9")
        val watch = HomeWatch(OnMove.Migrate)
        watch.returning(onStandby)
        assertEquals(SocketTicket(2), watch.asked.ticket)
        assertEquals(AskedWhere.Elsewhere, watch.asked.where)
        assertEquals(true, watch.unjudged(landed))
        assertEquals(HomeStep.Stay, watch.landed(before, renewed, landed, LinkAddresses.NotReported))
        assertEquals(
            HomeStep.Migrate,
            HomeWatch(OnMove.Migrate).landed(before, renewed, landed, LinkAddresses.NotReported),
            "a socket nothing was asked for is judged",
        )
    }

    private val tunnel = NetworkId.Link(NetworkKind.Vpn(emptySet()), 9L)

    private fun linksOf(vararg links: Pair<NetworkId, String>): LinkAddresses =
        LinkAddresses.Reported(links.associate { (id, host) -> id to setOf(IpAddress(host).asLinkAddress()) })

    @Test
    fun onlyAnAutomaticPolicyMoves() {
        assertEquals(OnMove.Migrate, onMoveOf(MigrationPolicy.Automatic))
        assertEquals(OnMove.Stay, onMoveOf(MigrationPolicy.Manual))
        assertEquals(OnMove.Stay, onMoveOf(MigrationPolicy.Forbidden))
    }
}

/** The socket [ticket] carrying on [host], on [network], as the loop publishes it. */
internal fun carried(
    host: String,
    network: NetworkId,
    ticket: Int = 1,
): Carried = Carried(SocketTicket(ticket), pathKeyOf(host, 0), network)

/** A reading of a monitor that reports no addresses. */
internal fun HomeWatch.up(
    id: NetworkId,
    source: RouteSource,
    carried: Carried,
): HomeStep = up(id, source, carried, LinkAddresses.NotReported)
