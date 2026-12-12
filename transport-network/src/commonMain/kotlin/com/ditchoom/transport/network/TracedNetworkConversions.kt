package com.ditchoom.transport.network

import com.ditchoom.network.BlockReason
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.MonitorCapability
import com.ditchoom.network.MonitorMechanism
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkInterfaceInfo
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.network.ReachResolution
import com.ditchoom.transport.trace.net.TracedBlockReason
import com.ditchoom.transport.trace.net.TracedCapability
import com.ditchoom.transport.trace.net.TracedInternetAccess
import com.ditchoom.transport.trace.net.TracedMechanism
import com.ditchoom.transport.trace.net.TracedNetworkId
import com.ditchoom.transport.trace.net.TracedNetworkKind
import com.ditchoom.transport.trace.net.TracedNetworkState
import com.ditchoom.transport.trace.net.TracedResolution
import com.ditchoom.transport.trace.osnet.OsLink

// The conversions between the monitor's network types and the plain values a trace records (the transport owns those).
// Every `when` is exhaustive over a sealed type, so a new case on either side does not compile until it is placed.

/** This state as a trace records it. */
public fun NetworkState.toTraced(): TracedNetworkState =
    when (this) {
        NetworkState.Unknown -> TracedNetworkState.Unknown
        NetworkState.Offline -> TracedNetworkState.Offline
        is NetworkState.LinkLocal -> TracedNetworkState.LinkLocal(id.toTraced())
        is NetworkState.Routable -> TracedNetworkState.Routable(id.toTraced(), internet.toTraced())
    }

/** The monitor's state for what a trace recorded. */
public fun TracedNetworkState.toNetworkState(): NetworkState =
    when (this) {
        TracedNetworkState.Unknown -> NetworkState.Unknown
        TracedNetworkState.Offline -> NetworkState.Offline
        is TracedNetworkState.LinkLocal -> NetworkState.LinkLocal(id.toNetworkId())
        is TracedNetworkState.Routable -> NetworkState.Routable(id.toNetworkId(), internet.toInternetAccess())
    }

public fun NetworkId.toTraced(): TracedNetworkId =
    when (this) {
        NetworkId.Unidentified -> TracedNetworkId.Unidentified
        is NetworkId.KindOnly -> TracedNetworkId.KindOnly(kind.toTraced())
        is NetworkId.Link -> TracedNetworkId.Link(kind.toTraced(), handle)
    }

public fun TracedNetworkId.toNetworkId(): NetworkId =
    when (this) {
        TracedNetworkId.Unidentified -> NetworkId.Unidentified
        is TracedNetworkId.KindOnly -> NetworkId.KindOnly(kind.toNetworkKind())
        is TracedNetworkId.Link -> NetworkId.Link(kind.toNetworkKind(), handle)
    }

public fun NetworkKind.toTraced(): TracedNetworkKind =
    when (this) {
        NetworkKind.Wifi -> TracedNetworkKind.Wifi
        NetworkKind.Cellular -> TracedNetworkKind.Cellular
        NetworkKind.Ethernet -> TracedNetworkKind.Ethernet
        is NetworkKind.Vpn -> TracedNetworkKind.Vpn(transports.mapTo(LinkedHashSet()) { it.toTraced() })
        is NetworkKind.Other -> TracedNetworkKind.Other(raw)
    }

public fun TracedNetworkKind.toNetworkKind(): NetworkKind =
    when (this) {
        TracedNetworkKind.Wifi -> NetworkKind.Wifi
        TracedNetworkKind.Cellular -> NetworkKind.Cellular
        TracedNetworkKind.Ethernet -> NetworkKind.Ethernet
        is TracedNetworkKind.Vpn -> NetworkKind.Vpn(transports.mapTo(LinkedHashSet()) { it.toNetworkKind() })
        is TracedNetworkKind.Other -> NetworkKind.Other(raw)
    }

public fun InternetAccess.toTraced(): TracedInternetAccess =
    when (this) {
        InternetAccess.Unobserved -> TracedInternetAccess.Unobserved
        InternetAccess.Observed.Confirmed -> TracedInternetAccess.Observed.Confirmed
        InternetAccess.Observed.Pending -> TracedInternetAccess.Observed.Pending
        InternetAccess.Observed.Limited -> TracedInternetAccess.Observed.Limited
        is InternetAccess.Observed.Blocked -> TracedInternetAccess.Observed.Blocked(reason.toTraced())
    }

public fun TracedInternetAccess.toInternetAccess(): InternetAccess =
    when (this) {
        TracedInternetAccess.Unobserved -> InternetAccess.Unobserved
        TracedInternetAccess.Observed.Confirmed -> InternetAccess.Observed.Confirmed
        TracedInternetAccess.Observed.Pending -> InternetAccess.Observed.Pending
        TracedInternetAccess.Observed.Limited -> InternetAccess.Observed.Limited
        is TracedInternetAccess.Observed.Blocked -> InternetAccess.Observed.Blocked(reason.toBlockReason())
    }

public fun BlockReason.toTraced(): TracedBlockReason =
    when (this) {
        BlockReason.CaptivePortal -> TracedBlockReason.CaptivePortal
        BlockReason.Suspended -> TracedBlockReason.Suspended
    }

public fun TracedBlockReason.toBlockReason(): BlockReason =
    when (this) {
        TracedBlockReason.CaptivePortal -> BlockReason.CaptivePortal
        TracedBlockReason.Suspended -> BlockReason.Suspended
    }

/** This capability as a trace records it: the mechanism and the resolution; the link-quality resolution is not recorded. */
public fun MonitorCapability.toTraced(): TracedCapability = TracedCapability(mechanism.toTraced(), resolution.toTraced())

/** The monitor's capability for what a trace recorded; link quality is [com.ditchoom.network.LinkQualityResolution.None]. */
public fun TracedCapability.toMonitorCapability(): MonitorCapability = MonitorCapability(mechanism.toMechanism(), resolution.toResolution())

public fun MonitorMechanism.toTraced(): TracedMechanism =
    when (this) {
        MonitorMechanism.PlatformSignalled -> TracedMechanism.PlatformSignalled
        is MonitorMechanism.Polled -> TracedMechanism.Polled(interval)
        MonitorMechanism.Static -> TracedMechanism.Static
        MonitorMechanism.Unknown -> TracedMechanism.Unknown
    }

public fun TracedMechanism.toMechanism(): MonitorMechanism =
    when (this) {
        TracedMechanism.PlatformSignalled -> MonitorMechanism.PlatformSignalled
        is TracedMechanism.Polled -> MonitorMechanism.Polled(interval)
        TracedMechanism.Static -> MonitorMechanism.Static
        TracedMechanism.Unknown -> MonitorMechanism.Unknown
    }

public fun ReachResolution.toTraced(): TracedResolution =
    when (this) {
        ReachResolution.RouteAndInternet -> TracedResolution.RouteAndInternet
        ReachResolution.RouteOnly -> TracedResolution.RouteOnly
        ReachResolution.LinkOnly -> TracedResolution.LinkOnly
        ReachResolution.Asserted -> TracedResolution.Asserted
    }

public fun TracedResolution.toResolution(): ReachResolution =
    when (this) {
        TracedResolution.RouteAndInternet -> ReachResolution.RouteAndInternet
        TracedResolution.RouteOnly -> ReachResolution.RouteOnly
        TracedResolution.LinkOnly -> ReachResolution.LinkOnly
        TracedResolution.Asserted -> ReachResolution.Asserted
    }

/**
 * The links of [interfaces] that are up and not loopback, as [OsLink]s.
 *
 * Down and loopback interfaces are dropped here rather than recorded and filtered later: a link that
 * is down carries no traffic, and `lo` carries the same two addresses on every device in the world.
 */
public fun osLinksFrom(interfaces: List<NetworkInterfaceInfo>): List<OsLink> =
    interfaces
        .filter { it.isUp && !it.isLoopback }
        .map { info -> OsLink(info.name, info.addresses.map { it.substringBefore('%') }) }

/** The trace event for the monitor emitting [state] at [at]. */
public fun netEvent(
    at: kotlin.time.Duration,
    state: NetworkState,
): com.ditchoom.transport.trace.TraceEvent.Net =
    com.ditchoom.transport.trace.TraceEvent
        .Net(at, state.toTraced())

/** The trace event for the monitor declaring [capability] at [at]. */
public fun netCapabilityEvent(
    at: kotlin.time.Duration,
    capability: MonitorCapability,
): com.ditchoom.transport.trace.TraceEvent.NetCapability =
    com.ditchoom.transport.trace.TraceEvent
        .NetCapability(at, capability.toTraced())
