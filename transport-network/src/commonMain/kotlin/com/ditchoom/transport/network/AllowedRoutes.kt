@file:OptIn(InternalAddressApi::class)

package com.ditchoom.transport.network

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.AroundVpn
import com.ditchoom.address.CarriedBy
import com.ditchoom.address.Dialed
import com.ditchoom.address.InterfaceKind
import com.ditchoom.address.InterfaceName
import com.ditchoom.address.InterfaceNamed
import com.ditchoom.address.InternalAddressApi
import com.ditchoom.address.InvalidInterfaceName
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpKind
import com.ditchoom.address.NetworkTraits
import com.ditchoom.address.NetworkVerdict
import com.ditchoom.address.kind
import com.ditchoom.address.verdictOn
import com.ditchoom.network.AddressOwner
import com.ditchoom.network.InterfaceState
import com.ditchoom.network.LinkAddresses
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkInterfaceInfo
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkObservation
import com.ditchoom.network.NetworkState
import com.ditchoom.network.NetworkUse
import com.ditchoom.network.asLinkAddress
import com.ditchoom.network.listNetworkInterfaces
import com.ditchoom.network.networkId
import com.ditchoom.network.switchesOfThisHost
import com.ditchoom.outcome.Value
import com.ditchoom.transport.BesideDefault
import com.ditchoom.transport.ConnectionNetwork
import com.ditchoom.transport.DefaultIs
import com.ditchoom.transport.DialRoute
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NetworkHere
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.NetworkStands
import com.ditchoom.transport.NetworksHere
import com.ditchoom.transport.RouteAnswer
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.asConnectionNetwork
import com.ditchoom.transport.beside
import com.ditchoom.transport.firstOf
import com.ditchoom.transport.refusalOf
import com.ditchoom.transport.standsBeside
import com.ditchoom.transport.toward
import com.ditchoom.transport.wayOver
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.takeWhile
import kotlin.concurrent.Volatile

/**
 * The networks of this device that one connection may use: what its config's choice leaves of what the device's monitor says. A connection that can move takes its
 * view of the device from here and from nowhere else, so its [RouteChoice] never hears of a network it may not use:
 *
 * - [monitor]: a default network that is not allowed is no network (one of a VPN: an unknown one), and the links that are not allowed are not there;
 * - [standby]: another radio that is not allowed is never asked for, nor moved onto;
 * - [system]: what puts a socket on the platform's default network, asked again before each socket is opened.
 *
 * With every network allowed each of them is the device's own.
 *
 * Whether a socket may be on a network beside a VPN is asked here too, of [around]: [on] as a socket is opened, [first] and [standby] before a
 * radio is asked for. What runs when a VPN comes up is ended and silenced by nothing; [standsOver] says that nothing new is to begin there.
 */
@InternalSocketApi
class AllowedRoutes(
    /** What the dial to [dialed] may use: every network where that is this host itself ([toward]). */
    private val allowed: AllowedNetworks,
    /** Whether it may go around a VPN: the protocol's default, or the app's word. */
    val around: AroundVpn,
    private val dialed: Dialed,
    private val device: NetworkMonitor,
    private val platform: BindingPlatform,
    private val switches: suspend (List<NetworkInterfaceInfo>) -> Set<String> = ::switchesOfThisHost,
    private val interfaces: suspend () -> List<NetworkInterfaceInfo> = ::listNetworkInterfaces,
) {
    /** The interfaces of a host that puts a socket on one of them, as [readCards] found them. */
    @Volatile
    private var read: List<NetworkInterfaceInfo> = emptyList()

    /** The names of those of [read] that lead to this host alone: a choice by kind finds no network in one beside the default. */
    @Volatile
    private var hostsOwn: Set<String> = emptySet()

    constructor(
        allowed: AllowedNetworks,
        around: AroundVpn,
        dialed: Dialed,
        device: NetworkMonitor,
    ) : this(allowed, around, dialed, device, bindingPlatform)

    /** The device as the connection sees it. */
    val monitor: NetworkMonitor = if (allowed == AllowedNetworks.All) device else AllowedMonitor(allowed, device) { traits(it) }

    /** Waits until the device has said what it is on: right after the process started it has not, and [system] would answer [NetworkRefusal.KindUntold]. */
    suspend fun heard() {
        device.state.takeWhile { it is NetworkState.Unknown }.collect { }
        readCards()
    }

    /** Reads the interfaces of a host that has several, off the caller's thread; [system] finds one among them that the choice names. */
    suspend fun readCards() {
        if (allowed != AllowedNetworks.All && platform == BindingPlatform.Posix) {
            val found = interfaces()
            hostsOwn = switches(found)
            read = found
        }
    }

    /** Whether the network [id] is still there, by the last [readCards] or the monitor's last word; what neither tells of is. */
    internal fun has(id: NetworkId): Boolean =
        when (platform) {
            BindingPlatform.Posix -> read.isEmpty() || read.any { it.id().isOnThe(id) }
            else ->
                when (val links = device.linkAddresses.value) {
                    is LinkAddresses.NotReported -> true
                    is LinkAddresses.Reported -> id in links.byLink
                }
        }

    /** The identity of the network [pin] names, of those the device is on; none when it left that one meanwhile. */
    internal fun idOf(
        pin: NetworkPin,
        state: NetworkState,
    ): NetworkId {
        for (id in listOf(state.networkId) + others(state.networkId)) {
            val bindable = id.pinOn(platform)
            if (bindable is Bindable.To && bindable.pin == pin) return id
        }
        return NetworkId.Unidentified
    }

    /** The device as it is, whatever is allowed. */
    internal val whole: NetworkMonitor get() = device

    /** What the default network of [state] is to a socket on another one, by [around]. */
    internal fun besideDefault(state: NetworkState): BesideDefault = around.beside(defaultIs(state))

    /** The platform's default route as a socket may take it now, or why it may not. */
    fun system(): RouteAnswer {
        if (allowed == AllowedNetworks.All) return RouteAnswer.By(DialRoute.OfTheSystem)
        val state = device.state.value
        if (state is NetworkState.Unknown) return RouteAnswer.Refused(refused(NetworkRefusal.KindUntold))
        if (state !is NetworkState.Up) return RouteAnswer.Refused(refused(NetworkRefusal.NoneIsHere))
        val traits = traits(state.id)
        val verdict = allowed.verdictOn(traits)
        if (verdict != NetworkVerdict.Allowed) {
            val why = refusalOf(listOf(verdict))
            // A phone's other radio is asked for ([first]); a host with several cards has them all at once.
            return if (platform == BindingPlatform.Posix) beside(state, why) else RouteAnswer.Refused(refused(why))
        }
        return when (val bindable = state.id.pinOn(platform)) {
            is Bindable.To ->
                allowed.firstOf(
                    NetworksHere.Told(listOf(NetworkHere(traits, bindable.pin, defaultIs(state)))),
                    dialed,
                    around,
                )
            is Bindable.Not -> RouteAnswer.Refused(refused(NetworkRefusal.CannotChoose))
        }
    }

    /** The way over an allowed network that the device is on beside its default one, or why there is none: [why], what is told of the default one, else. */
    fun beside(
        state: NetworkState,
        why: NetworkRefusal,
    ): RouteAnswer {
        var refusal = why
        for (id in others(state.networkId)) {
            val traits = traits(id)
            when (val verdict = allowed.verdictOn(if (isHostsOwn(id)) traits.ofNoToldKind() else traits)) {
                NetworkVerdict.Allowed -> {
                    val bindable = id.pinOn(platform)
                    if (bindable is Bindable.To) {
                        when (val beside = around.beside(defaultIs(state, bindable.pin))) {
                            is BesideDefault.May -> return RouteAnswer.By(
                                wayOver(NetworkHere(traits, bindable.pin, defaultIs(state)), beside),
                            )
                            is BesideDefault.No -> refusal = beside.why
                        }
                    }
                }
                else -> if (refusal == NetworkRefusal.NoneIsHere) refusal = refusalOf(listOf(verdict))
            }
        }
        return RouteAnswer.Refused(refused(refusal))
    }

    /** The networks the device is on beside [default], as far as they are told. */
    private fun others(default: NetworkId): List<NetworkId> =
        when (platform) {
            BindingPlatform.Posix -> read.filter { it.state == InterfaceState.Up.Linked }.map { it.id() }.filter { !it.isOnThe(default) }
            else ->
                when (val links = device.linkAddresses.value) {
                    is LinkAddresses.NotReported -> emptyList()
                    is LinkAddresses.Reported -> links.byLink.keys.filter { it != default }
                }
        }

    private fun isHostsOwn(id: NetworkId): Boolean = hostsOwn.isNotEmpty() && read.any { it.name in hostsOwn && it.id().isOnThe(id) }

    /** These traits without the kind: what is left to choose the network by is its name and its addresses. */
    private fun NetworkTraits.ofNoToldKind() = NetworkTraits(CarriedBy.Untold, named, addresses)

    /** What is known of the network [id]: what the monitor says, and on a host with several cards what the interface itself says. */
    internal fun traits(id: NetworkId): NetworkTraits {
        val told = traitsOf(id, device.linkAddresses.value)
        val card = read.firstOrNull { it.id().isOnThe(id) } ?: return told
        val by = if (told.carriedBy is CarriedBy.Untold) card.kind.carriedBy() else told.carriedBy
        return NetworkTraits(by, card.named(), told.addresses + card.addresses)
    }

    /** What puts a socket on the network [pin] names, asked as the socket is opened; or why it may not be put there now. */
    fun on(pin: NetworkPin): BindAnswer =
        when (val beside = around.beside(defaultIs(device.state.value, pin))) {
            is BesideDefault.May -> BindAnswer.By(beside.on(pin))
            is BesideDefault.No -> BindAnswer.Refused(refused(beside.why))
        }

    /** How the network [pin] names stands for a connection on it: beside a VPN that came up it carries what runs, and nothing new ([NetworkStands.BesideVpn]). */
    internal fun standsOver(pin: NetworkPin): NetworkStands {
        val state = device.state.value
        return standing(defaultIs(state, pin), state)
    }

    /** [standsOver], now and each time it changes. */
    fun standing(pin: NetworkPin): Flow<NetworkStands> = device.state.map { standsOver(pin) }.distinctUntilChanged()

    /** The network [id], in the words a choice of networks is written in. */
    fun named(id: NetworkId): ConnectionNetwork = traits(id).asConnectionNetwork()

    /**
     * As [standsOver], of a connection that finds its way by itself and is on [on] now, the platform's route to its peer leading [leads]. Where
     * the system routes it, a route that leads here is no VPN's, and [isOvertaken] says what may be one.
     */
    fun standsOver(
        on: NetworkId,
        leads: RouteLeads,
    ): NetworkStands {
        val state = device.state.value
        if (on.isIn(state)) return NetworkStands.Yet
        val isRouted = allowed == AllowedNetworks.All
        if (isRouted && (leads == RouteLeads.Here || !around.isOvertaken(on, state))) return NetworkStands.Yet
        return standing(defaultIs(state), state)
    }

    // The monitor not having said anything is no VPN that came up.
    private fun standing(
        default: DefaultIs,
        state: NetworkState,
    ): NetworkStands = if (state is NetworkState.Unknown) NetworkStands.Yet else around.standsBeside(default, state.networkId.number())

    /**
     * Whether a socket may be bound to [address], one of this device's, and so whether a peer may be told of it: a candidate of ICE, an address
     * offered to move to. An address that no network is known to hold is one beside the VPN, while there is one: but one of [sources] is the
     * default network's own, whatever that is, and goes around nothing. A system that tells no network's addresses, or cannot say that its
     * default network is no VPN (the JVM of a desktop), can still be asked for those.
     */
    fun at(
        address: IpAddress,
        sources: SystemSources = SystemSources.Untold,
    ): AddressUse {
        if (address.kind == IpKind.Loopback) return AddressUse.With(NetworkBinding.DefaultRoute)
        val links = device.linkAddresses.value
        val state = device.state.value
        val owner = links.holderOf(address)
        val holder =
            when {
                owner is AddressOwner.Link -> Holder.Is(owner.id)
                sources is SystemSources.Are && address in sources.addresses -> Holder.Is(state.networkId)
                else -> Holder.Untold
            }
        val traits =
            when {
                owner is AddressOwner.Link -> traitsOf(owner.id, links)
                holder is Holder.Is -> NetworkTraits(holder.network.carriedBy(), InterfaceNamed.Untold, setOf(address))
                else -> NetworkTraits(CarriedBy.Untold, InterfaceNamed.Untold, setOf(address))
            }
        val verdict = allowed.verdictOn(traits)
        if (verdict != NetworkVerdict.Allowed) return AddressUse.Not(refused(refusalOf(listOf(verdict))))
        val default =
            when {
                holder is Holder.Is && holder.network == state.networkId -> DefaultIs.ThisNetwork
                // It has no way off its links, so there is no VPN that carries all it sends.
                sources is SystemSources.None && defaultIs(state) == DefaultIs.Untold -> DefaultIs.NoVpn
                else -> defaultIs(state)
            }
        return when (val beside = around.beside(default)) {
            is BesideDefault.No -> AddressUse.Not(refused(beside.why))
            is BesideDefault.May ->
                AddressUse.With(
                    when (holder) {
                        is Holder.Is -> holder.network.bindingBy(beside)
                        Holder.Untold -> NetworkBinding.DefaultRoute
                    },
                )
        }
    }

    /** The network an address belongs to. */
    private sealed interface Holder {
        class Is(
            val network: NetworkId,
        ) : Holder

        data object Untold : Holder
    }

    /** Android routes a socket by its network and not by its address; every other system goes by the address. */
    private fun NetworkId.bindingBy(beside: BesideDefault.May): NetworkBinding =
        when (platform) {
            BindingPlatform.Android ->
                when (val pin = pinOn(platform)) {
                    is Bindable.To -> beside.on(pin.pin)
                    is Bindable.Not -> NetworkBinding.DefaultRoute
                }
            BindingPlatform.Apple, BindingPlatform.Posix, BindingPlatform.None -> NetworkBinding.DefaultRoute
        }

    /** What the default network of [state] is to a socket on the network [pin] names. */
    private fun defaultIs(
        state: NetworkState,
        pin: NetworkPin,
    ): DefaultIs {
        val named = state.networkId.pinOn(platform)
        return if (named is Bindable.To && named.pin == pin) DefaultIs.ThisNetwork else defaultIs(state)
    }

    private fun defaultIs(state: NetworkState): DefaultIs = defaultRouteOf(state).toOthers()

    /** The dial's failure for [why]. */
    fun refused(why: NetworkRefusal): TransportFailure.Connect.NoAllowedNetwork = TransportFailure.Connect.NoAllowedNetwork(dialed, why)

    /** Whether the network of [radio] may be used, as far as is known before it is asked for: of one that is attached, by its own links. */
    internal fun may(radio: NetworkKind.Radio): NetworkVerdict {
        val links = device.linkAddresses.value
        val attached = links.of(radio)
        if (attached.isEmpty()) return allowed.verdictOn(NetworkId.KindOnly(radio), links)
        val verdicts = attached.map { allowed.verdictOn(it, links) }
        return if (NetworkVerdict.Allowed in verdicts) NetworkVerdict.Allowed else verdicts.first()
    }

    /**
     * Which network a connection opens its first socket on, where a socket can be put on the network of each of [radios]. The platform's default
     * network if it is allowed; else another radio's that is, though beside a VPN, or a network that may be one, only as [around] says. A Wi-Fi that is not here is not asked for, as no asking brings it: the dial fails at once. Mobile is asked for, and held also where
     * it is the default one, when Wi-Fi is not allowed: the system gives mobile up as soon as there is Wi-Fi.
     */
    fun first(radios: Set<NetworkKind.Radio>): FirstRoute {
        val system = system()
        if (allowed == AllowedNetworks.All) return FirstRoute.System
        val may = radios.filter { may(it) == NetworkVerdict.Allowed }
        if (system is RouteAnswer.By) {
            val leavesMobile =
                device.state.value.networkId
                    .kindOrNone() == NetworkKind.Cellular &&
                    NetworkKind.Cellular in may
            return if (leavesMobile && NetworkKind.Wifi !in may) FirstRoute.Of(NetworkKind.Cellular) else FirstRoute.System
        }
        if (radios.isEmpty()) {
            // A host with several cards was asked for each of them ([system]): its word is the reason.
            val why =
                if (platform ==
                    BindingPlatform.Posix
                ) {
                    (system as RouteAnswer.Refused).failure
                } else {
                    refused(NetworkRefusal.CannotChoose)
                }
            return FirstRoute.None(why)
        }
        val links = device.linkAddresses.value
        val radio = may.firstOrNull { it == NetworkKind.Cellular || links is LinkAddresses.NotReported || links.of(it).isNotEmpty() }
        val none = FirstRoute.None((system as RouteAnswer.Refused).failure)
        if (radio == null) return none
        val default = defaultIs(device.state.value)
        return when (val beside = around.beside(default)) {
            is BesideDefault.May -> FirstRoute.Of(radio)
            // Of a network that is not told, that says more: the user may have no VPN to switch off.
            is BesideDefault.No -> if (default == DefaultIs.Untold) none else FirstRoute.None(refused(beside.why))
        }
    }

    /** [source], in which a radio that is not allowed is one the user forbids. */
    fun standby(source: StandbySource): StandbySource =
        when {
            allowed == AllowedNetworks.All -> source
            source is StandbySource.Holdable -> AllowedHolds(this, source)
            source is StandbySource.Claimable -> AllowedClaims(this, source)
            else -> source
        }
}

/** What a socket is opened with, to be on the network it is wanted on ([AllowedRoutes.on]). */
@InternalSocketApi
sealed interface BindAnswer {
    @Value
    class By(
        val binding: NetworkBinding,
    ) : BindAnswer

    /** It may not be put there now. */
    @Value
    class Refused(
        val failure: TransportFailure.Connect.NoAllowedNetwork,
    ) : BindAnswer
}

/** Which of its addresses the system sends from when a socket names none: what its table of routes says, whether or not a monitor can name the network. */
@InternalSocketApi
sealed interface SystemSources {
    /** It was not asked. */
    data object Untold : SystemSources

    /** It knows no way to anywhere but its own links. */
    data object None : SystemSources

    /** One of each family that has a way out. */
    @Value
    class Are(
        val addresses: Set<IpAddress>,
    ) : SystemSources
}

/** Whether one of the device's addresses may be used, and told to a peer ([AllowedRoutes.at]). */
@InternalSocketApi
sealed interface AddressUse {
    /** Bind a socket to it, opened with [binding]. */
    @Value
    class With(
        val binding: NetworkBinding,
    ) : AddressUse

    /** Neither bind to it nor tell it, for [failure]. */
    @Value
    class Not(
        val failure: TransportFailure.Connect.NoAllowedNetwork,
    ) : AddressUse
}

/** Which network a connection's first socket opens on ([AllowedRoutes.first]). */
@InternalSocketApi
sealed interface FirstRoute {
    /** The platform's default one. */
    data object System : FirstRoute

    /** The one [radio] attaches, whatever the default is. */
    @Value
    class Of(
        val radio: NetworkKind.Radio,
    ) : FirstRoute

    /** None: the dial fails as [failure]. */
    @Value
    class None(
        val failure: TransportFailure.Connect.NoAllowedNetwork,
    ) : FirstRoute
}

/**
 * The one network that has [address]; one that two of them have is of neither. An IPv4 address that a network without IPv4 lends to its
 * applications (192.0.0.0/29, RFC 7335) is in no network's list, and is of the one network that has no IPv4 address, if there is one only.
 */
@InternalSocketApi
fun LinkAddresses.holderOf(address: IpAddress): AddressOwner =
    when (this) {
        is LinkAddresses.NotReported -> AddressOwner.NotReported
        is LinkAddresses.Reported -> {
            val asked = address.asLinkAddress()
            val having =
                byLink.filterValues { asked in it }.keys.ifEmpty {
                    if (asked.isLent()) {
                        byLink
                            .filterValues(
                                ::hasNoIpv4,
                            ).keys
                    } else {
                        emptySet()
                    }
                }
            having.singleOrNull()?.let { AddressOwner.Link(it) } ?: AddressOwner.Unclaimed
        }
    }

private fun hasNoIpv4(addresses: Set<IpAddress>): Boolean = addresses.none { it is IpAddress.V4 }

private fun IpAddress.isLent(): Boolean = this is IpAddress.V4 && bits ushr LENT_PREFIX_SHIFT == LENT_PREFIX

private const val LENT_PREFIX = 0x18000000

private const val LENT_PREFIX_SHIFT = 3

private fun LinkAddresses.of(radio: NetworkKind.Radio): List<NetworkId> =
    when (this) {
        is LinkAddresses.NotReported -> emptyList()
        is LinkAddresses.Reported -> byLink.keys.filter { it.kindOrNone() == radio }
    }

private fun NetworkId.kindOrNone(): NetworkKind =
    when (this) {
        is NetworkId.Link -> kind
        is NetworkId.KindOnly -> kind
        is NetworkId.Unidentified -> NONE
    }

private val NONE = NetworkKind.Other("unidentified")

/** What tells this network from the next one of its kind, where the system numbers them. */
private fun NetworkId.number(): Long =
    when (this) {
        is NetworkId.Link -> handle
        is NetworkId.KindOnly, is NetworkId.Unidentified -> 0L
    }

/**
 * Whether [state] names a VPN that came up beside [on], the network of a connection the platform routes, which that may not go around. A network
 * of no name counts as one after a named one only: a desktop's JVM names none.
 */
@InternalSocketApi
fun AroundVpn.isOvertaken(
    on: NetworkId,
    state: NetworkState,
): Boolean {
    if (state is NetworkState.Unknown || on.isIn(state)) return false
    val route = defaultRouteOf(state)
    val isNews = route is DefaultRoute.Tunnel || defaultRouteOf(NetworkState.LinkLocal(on)) is DefaultRoute.Bare
    return isNews && beside(route) is BesideDefault.No
}

private fun NetworkInterfaceInfo.id(): NetworkId.Link = NetworkId.Link(kind, index.value)

/** Whether this is the network [state] names. */
private fun NetworkId.isIn(state: NetworkState): Boolean = this == state.networkId || isOnThe(state.networkId)

/** The same interface, whatever kind each side took it for. */
private fun NetworkId.isOnThe(other: NetworkId): Boolean = this is NetworkId.Link && other is NetworkId.Link && handle == other.handle

/** An interface whose name no choice can be written with (Windows has spaces in some) has none told. */
private fun NetworkInterfaceInfo.named(): InterfaceNamed =
    try {
        InterfaceNamed.As(InterfaceName(name))
    } catch (_: InvalidInterfaceName) {
        InterfaceNamed.Untold
    }

/** Whether network [id], with the addresses [links] give it, may be used. */
internal fun AllowedNetworks.verdictOn(
    id: NetworkId,
    links: LinkAddresses,
): NetworkVerdict = verdictOn(traitsOf(id, links))

private fun traitsOf(
    id: NetworkId,
    links: LinkAddresses,
): NetworkTraits {
    val addresses =
        when (links) {
            is LinkAddresses.NotReported -> emptySet<IpAddress>()
            is LinkAddresses.Reported -> links.byLink[id].orEmpty()
        }
    // No monitor says which interface a network is on.
    return NetworkTraits(id.carriedBy(), InterfaceNamed.Untold, addresses)
}

private fun NetworkId.carriedBy(): CarriedBy =
    when (this) {
        is NetworkId.Link -> kind.carriedBy()
        is NetworkId.KindOnly -> kind.carriedBy()
        is NetworkId.Unidentified -> CarriedBy.Untold
    }

/** What carries a network of this kind in the end. A VPN counts as the networks below it: this is the one place that says so. */
internal fun NetworkKind.carriedBy(): CarriedBy =
    when (this) {
        is NetworkKind.Wifi -> CarriedBy.Kinds(InterfaceKind.Wifi)
        is NetworkKind.Cellular -> CarriedBy.Kinds(InterfaceKind.Cellular)
        is NetworkKind.Ethernet -> CarriedBy.Kinds(InterfaceKind.Wired)
        // It may be a VPN, as every VPN of an iPhone is: what carries it is not known.
        is NetworkKind.Other -> CarriedBy.Untold
        is NetworkKind.Vpn -> {
            val below = transports.map { it.carriedBy() }
            val kinds = below.filterIsInstance<CarriedBy.Kinds>().flatMap { it.others + it.first }
            // One network below that is not told, or is of another kind, may be any: the tunnel's kind is not known then.
            if (kinds.isEmpty() ||
                below.any { it !is CarriedBy.Kinds }
            ) {
                CarriedBy.Untold
            } else {
                CarriedBy.Kinds(kinds.first(), kinds.drop(1).toSet())
            }
        }
    }

/** [device], in which a network that [allowed] does not name is not there. */
private class AllowedMonitor(
    private val allowed: AllowedNetworks,
    private val device: NetworkMonitor,
    private val traits: (NetworkId) -> NetworkTraits,
) : NetworkMonitor by device {
    override val state: StateFlow<NetworkState> = SeenIn(device) { device.state.value.seen() }

    override val linkAddresses: StateFlow<LinkAddresses> = SeenIn(device) { device.linkAddresses.value.seen() }

    override val observations: Flow<NetworkObservation>
        get() =
            device.observations.map {
                val seen = it.state.seen()
                when (it) {
                    is NetworkObservation.Sequenced -> NetworkObservation.Sequenced(seen, it.sequence)
                    is NetworkObservation.Unsequenced -> NetworkObservation.Unsequenced(seen)
                }
            }

    private fun NetworkState.seen(): NetworkState =
        when {
            this !is NetworkState.Up || allowed.verdictOn(traits(id)) == NetworkVerdict.Allowed -> this
            // A VPN that is not allowed is still a VPN: what goes beside it is [AroundVpn]'s to say.
            defaultRouteOf(this) is DefaultRoute.Bare -> NetworkState.Offline
            else -> NetworkState.Unknown
        }

    private fun LinkAddresses.seen(): LinkAddresses =
        when (this) {
            is LinkAddresses.NotReported -> this
            is LinkAddresses.Reported ->
                LinkAddresses.Reported(
                    byLink.filterKeys { allowed.verdictOn(traits(it)) == NetworkVerdict.Allowed },
                )
        }

    /** The device's; a connection closes no monitor. */
    override fun close() = Unit
}

/** What [look] sees of [device] now, and each time that changes. */
@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
private class SeenIn<T>(
    private val device: NetworkMonitor,
    private val look: () -> T,
) : StateFlow<T> {
    override val value: T get() = look()

    override val replayCache: List<T> get() = listOf(value)

    // Both decide whether a network is allowed: its kind, and an address it holds.
    override suspend fun collect(collector: FlowCollector<T>): Nothing {
        combine(device.state, device.linkAddresses) { _, _ -> look() }.distinctUntilChanged().collect(collector)
        awaitCancellation() // The flows of a device never complete.
    }
}

/** [source], whose radios that are not allowed are forbidden ones. */
private open class AllowedClaims(
    private val routes: AllowedRoutes,
    private val source: StandbySource.Claimable,
) : StandbySource.Claimable {
    override val pace: StandbyPace get() = source.pace

    override fun useAhead(radio: NetworkKind.Radio): RadioTerms =
        if (routes.may(radio) == NetworkVerdict.Allowed) source.useAhead(radio) else RadioTerms.Said(NetworkUse.Forbidden)

    override fun <R : NetworkKind.Radio> claim(
        beside: BesideDefault.May,
        radio: R,
    ): StandbyHold<R> = if (routes.may(radio) == NetworkVerdict.Allowed) source.claim(beside, radio) else NothingHeld
}

private class AllowedHolds(
    private val routes: AllowedRoutes,
    private val source: StandbySource.Holdable,
) : AllowedClaims(routes, source),
    StandbySource.Holdable {
    override fun standing(): StandbyGrant = source.standing()

    /** Nothing is kept of a radio that is not allowed, which is no refusal: the choice of networks stands above the wish for a spare. */
    override fun keep(beside: BesideDefault.May): StandbyHold<NetworkKind.Cellular> =
        if (routes.may(NetworkKind.Cellular) == NetworkVerdict.Allowed) source.keep(beside) else NothingHeld
}

private data object NothingHeld : StandbyHold<Nothing> {
    override fun now(): StandbyNow = StandbyNow.Unattached

    override val changes: Flow<StandbyNow> = emptyFlow()

    override fun release() = Unit
}
