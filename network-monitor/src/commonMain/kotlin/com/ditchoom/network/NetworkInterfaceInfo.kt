package com.ditchoom.network

import com.ditchoom.address.InterfaceIndex
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpParse
import com.ditchoom.network.internal.blockingWork
import com.ditchoom.outcome.Value
import kotlinx.coroutines.withContext

/**
 * A point-in-time snapshot of one local network interface and its assigned IP addresses — the raw
 * material an ICE agent gathers host candidates from (RFC 8445 §5.1.1), and a standalone primitive for
 * a WebRTC / P2P layer built on this library.
 *
 * [kind] is best-effort: [NetworkKind.Other] on the raw-scan platforms (desktop JVM / Android / Node —
 * a bare interface scan cannot tell Wi-Fi from Ethernet), semantically classified on Linux native
 * (from `/sys/class/net`).
 *
 * ```
 * val candidates =
 *     listNetworkInterfaces()
 *         .filter { it.state == InterfaceState.Up.Linked }
 *         .flatMap { it.addresses }
 * ```
 */
@Value
class NetworkInterfaceInfo(
    /** The name the system gives it (`en0`, `eth0`), for a person and for the system's own calls: on Windows it may hold spaces. */
    val name: String,
    /** The number the system gives it. Node tells none: it is 0 there, which no interface has. */
    val index: InterfaceIndex,
    val kind: NetworkKind,
    /** The addresses it holds; an IPv6 link-local one has the [zone][IpAddress.V6.zone] of this interface where the platform tells it. */
    val addresses: List<IpAddress>,
    val state: InterfaceState,
)

/** Whether a network interface carries traffic, and whose. */
sealed interface InterfaceState {
    /** It carries nothing, whatever addresses it holds; or it vanished while it was read. */
    data object Down : InterfaceState

    /** It carries traffic. */
    sealed interface Up : InterfaceState {
        /** Only this host is on it (`lo`, `lo0`). */
        data object Loopback : Up

        /** It leads to other hosts: a network, a tunnel, a virtual switch. */
        data object Linked : Up
    }
}

/** The two flags every platform has of an interface, as its state. */
internal fun interfaceStateOf(
    up: Boolean,
    loopback: Boolean,
): InterfaceState =
    when {
        !up -> InterfaceState.Down
        loopback -> InterfaceState.Up.Loopback
        else -> InterfaceState.Up.Linked
    }

/** The addresses among what a platform printed; text that is none is left out. */
internal fun addressesOf(printed: Iterable<String>): List<IpAddress> =
    printed.mapNotNull {
        when (val parsed = IpAddress.parse(it)) {
            is IpParse.Parsed -> parsed.address
            is IpParse.Invalid -> null
        }
    }

/**
 * The host's network interfaces and their assigned IP addresses — a point-in-time snapshot. Contrast
 * the reactive [NetworkMonitor.state] (identity via [NetworkState.networkId]), which tracks only the
 * single *primary* link over time; this returns *every* interface at once.
 *
 * Intended for ICE host-candidate gathering and network diagnostics. Includes down and loopback
 * interfaces (filter by [NetworkInterfaceInfo.state] as the use case needs). Returns an empty list on platforms that cannot enumerate interfaces — the browser
 * (JS-in-a-page and Wasm) has no interface list by design — and on any lookup failure.
 *
 * Safe to call from any thread, including the Android main thread or a desktop UI thread: the scan
 * runs on an IO dispatcher, never on the caller's thread.
 */
suspend fun listNetworkInterfaces(): List<NetworkInterfaceInfo> = withContext(blockingWork) { platformNetworkInterfaces() }

/** The interface scan [listNetworkInterfaces] runs, on the calling thread. */
internal expect fun platformNetworkInterfaces(): List<NetworkInterfaceInfo>
