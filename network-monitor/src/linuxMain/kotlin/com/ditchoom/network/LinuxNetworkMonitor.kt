@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.network

import com.ditchoom.address.InterfaceIndex
import com.ditchoom.networkmonitor.netlink.*
import kotlinx.cinterop.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import platform.linux.freeifaddrs
import platform.linux.getifaddrs
import platform.linux.ifaddrs
import platform.posix.*
import kotlin.concurrent.AtomicInt

/**
 * Linux [NetworkMonitor] using netlink sockets for event-driven network change detection.
 *
 * Uses `AF_NETLINK` / `NETLINK_ROUTE` bound to the `RTMGRP_LINK`, `RTMGRP_IPV4_IFADDR`,
 * `RTMGRP_IPV6_IFADDR`, `RTMGRP_IPV4_ROUTE` and `RTMGRP_IPV6_ROUTE` multicast groups, so the kernel
 * pushes link, address **and route** changes. The route groups are not completeness — they are
 * load-bearing for the rung: the default route alone decides [NetworkState.LinkLocal] vs
 * [NetworkState.Routable] (RFC_NETWORK_REACHABILITY §1.1), and a route can change with no link or
 * address event at all — `ip route del default` touches nothing else, and the common DHCP sequence
 * installs the default route *after* the address is already configured. With only the link/ifaddr
 * groups either transition would go unseen and the monitor would hold the wrong rung indefinitely.
 * On each notification, re-resolves the actual state via `RTM_GETROUTE` plus `getifaddrs()`.
 *
 * This hybrid approach avoids parsing complex netlink message *attributes* on the notification path
 * while still being event-driven (no polling).
 *
 * Its capability is [ReachResolution.RouteOnly]: the kernel knows about links and routes and nothing
 * about whether traffic reaches the internet, so every [NetworkState.Routable] carries
 * [InternetAccess.Unobserved]. The top rung needs NetworkManager's `NMConnectivityState` over D-Bus,
 * deferred by RFC_NETWORK_REACHABILITY §8.2 — and deferrable precisely because [capability] is a value
 * read at construction, so upgrading this to [ReachResolution.RouteAndInternet] later is
 * source-compatible.
 *
 * The route half is the §1.1 fix: the pre-RFC monitor reported plain `AVAILABLE` whenever any
 * non-loopback interface was up, so a container with only `docker0` and no default route looked
 * identical to a working uplink. It now reports [NetworkState.LinkLocal] there — which is honest, and
 * still useful, since mDNS and multicast work on it.
 */
class LinuxNetworkMonitor : NetworkMonitor {
    private val _state = MutableStateFlow<NetworkState>(NetworkState.Unknown)
    override val state: StateFlow<NetworkState> = _state.asStateFlow()

    /**
     * One bump per netlink wake-up (ENOBUFS included — a drop *is* an observation the kernel tried to
     * deliver), whatever number of messages waited then ([readWhatWaits]), so this counts deliveries,
     * not messages — still a faithful density signal: a flapping link produces many
     * deliveries, most of which re-resolve to an unchanged [NetworkState] that [state] de-dupes away.
     */
    private val observationRelay = ObservationRelay(_state)
    override val observationCount: StateFlow<Long> = observationRelay.count
    override val observations: Flow<NetworkObservation> = observationRelay.observations

    /**
     * Link, address and route netlink multicast (the five `RTMGRP_*` groups in the class KDoc) — the
     * kernel pushes, we never poll — and the kernel resolves routes but never probes the internet
     * (RFC §8.2).
     */
    override val capability: MonitorCapability =
        MonitorCapability(MonitorMechanism.PlatformSignalled, ReachResolution.RouteOnly)

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val listening: Listening = openListening()

    /** The netlink reader; ends once it has left the netlink descriptor. Test seam for "close ends the reader". */
    internal var reader: Job = Job().also { it.complete() }
        private set

    init {
        // A synchronous seed, not the network talking: published without advancing the count.
        observationRelay.publish(resolveNetworkState())

        if (listening is Listening.Open) {
            val descriptors = listening.descriptors
            // ATOMIC: the reader must start even if [close] cancels the scope first, because it is a party to the
            // descriptors and the last party out closes them. (startOwed is :io's, which this module does not depend on.)
            @Suppress("ATOMIC_START")
            reader =
                scope.launch(start = CoroutineStart.ATOMIC) {
                    // Allocate a native scratch buffer once, reuse across netlink recvs. A raw malloc/free
                    // off nativeHeap, so it is released when the coroutine exits — no GC-managed ByteArray
                    // and no per-iteration pin/unpin. A plain allocArray rather than a PlatformBuffer keeps
                    // the com.ditchoom:buffer dependency out of this module's surface.
                    val scratch = nativeHeap.allocArray<ByteVar>(SCRATCH_BYTES)
                    val waits = nativeHeap.allocArray<pollfd>(2)
                    try {
                        listenWhile(
                            isActive = { isActive },
                            // Closing a descriptor does not wake a thread blocked on it, and netlink refuses
                            // shutdown(2) (ENOTSUP), so the wait is a poll on the netlink socket and on a pipe
                            // [close] writes to.
                            wait = {
                                waits[0].fd = descriptors.netlink
                                waits[0].events = POLLIN.toShort()
                                waits[0].revents = 0
                                waits[1].fd = descriptors.wakeRead
                                waits[1].events = POLLIN.toShort()
                                waits[1].revents = 0
                                if (poll(waits, 2.convert(), -1) < 0) {
                                    if (errno == EINTR) Waited.Interrupted else Waited.Ended
                                } else if (waits[1].revents.toInt() != 0) {
                                    Waited.Ended
                                } else {
                                    Waited.Readable
                                }
                            },
                            receive = { recv(descriptors.netlink, scratch, SCRATCH_BYTES.convert(), MSG_DONTWAIT) },
                            receiveErrno = { errno },
                            // One re-resolution, one publication: link, route and identity come from the same
                            // pass, so a collector can never see a new link beside the old route. One call
                            // publishes and counts, so the observation carries what this delivery resolved to
                            // — including a re-resolution that changed nothing.
                            resolve = { observationRelay.record(resolveNetworkState()) },
                        )
                    } finally {
                        nativeHeap.free(waits)
                        nativeHeap.free(scratch)
                        descriptors.leave()
                    }
                }
        }
    }

    override fun close() {
        if (listening is Listening.Open) listening.descriptors.beginClose()
        scope.cancel()
    }

    /** Whether there is a netlink socket to listen on. */
    private sealed interface Listening {
        data object None : Listening

        class Open(
            val descriptors: NetlinkDescriptors,
        ) : Listening
    }

    /**
     * The netlink socket and the pipe that wakes its reader, closed by whichever of the reader and [beginClose]
     * leaves last. Closing the netlink descriptor under a reader blocked on it would not wake the reader, and its
     * number could be reused by another thread's `socket()` before the reader looked again, so nothing closes
     * a descriptor the reader may still name.
     */
    private class NetlinkDescriptors(
        val netlink: Int,
        val wakeRead: Int,
        private val wakeWrite: Int,
    ) {
        /** The reader, and [beginClose]'s caller. */
        private val parties = AtomicInt(2)
        private val closeBegun = AtomicInt(0)

        /** Wakes the reader to end, once however often it is called. */
        fun beginClose() {
            if (!closeBegun.compareAndSet(0, 1)) return
            memScoped {
                val wake = alloc<ByteVar>()
                wake.value = 1
                write(wakeWrite, wake.ptr, 1.convert())
            }
            leave()
        }

        fun leave() {
            if (parties.decrementAndGet() != 0) return
            close(netlink)
            close(wakeRead)
            close(wakeWrite)
        }
    }

    private fun openListening(): Listening {
        val netlink = createNetlinkSocket()
        if (netlink < 0) return Listening.None
        return memScoped {
            val ends = allocArray<IntVar>(2)
            if (nm_pipe_cloexec(ends) < 0) {
                close(netlink)
                Listening.None
            } else {
                Listening.Open(NetlinkDescriptors(netlink, ends[0], ends[1]))
            }
        }
    }

    /**
     * A default route resolved from a netlink dump. Sealed so the "no default route" case is a
     * distinct, named state rather than a `null` output-interface index paired with a meaningless
     * metric — the two can never be observed apart.
     */
    internal sealed interface DefaultRoute {
        /** The lowest-metric default route: [oif] output-interface index (always > 0), [metric] its RTA_PRIORITY. */
        data class Via(
            val oif: InterfaceIndex,
            val metric: Int,
        ) : DefaultRoute

        /** No default route was present. */
        data object None : DefaultRoute
    }

    /**
     * The host's primary link, carrying **why** it is primary — which is the whole point: an interface
     * that owns the default route and one that merely happens to be up are different rungs of the ladder
     * ([NetworkState.Routable] vs [NetworkState.LinkLocal]), and the pre-RFC monitor lost that
     * distinction by returning only a [NetworkId].
     *
     * [id] is on the interface so a caller wanting identity alone (`primaryNetworkId`, the netns harness)
     * needs no `when`, exactly as [NetworkState.Up] does it.
     */
    internal sealed interface PrimaryLink {
        val id: NetworkId

        /** A default route resolved; new connections leave the host through this link. */
        data class Routed(
            override val id: NetworkId,
        ) : PrimaryLink

        /** A non-loopback link is up but no default route resolves — link-local reach only. */
        data class Unrouted(
            override val id: NetworkId,
        ) : PrimaryLink

        /** No non-loopback link is up. */
        data object NoLink : PrimaryLink {
            override val id: NetworkId get() = NetworkId.Unidentified
        }

        /** `getifaddrs` itself failed — we do not know, which is not the same as knowing there is nothing. */
        data object Undetermined : PrimaryLink {
            override val id: NetworkId get() = NetworkId.Unidentified
        }
    }

    /**
     * Outcome of the `getifaddrs` link scan. Sealed rather than a `String?` because "the scan failed" and
     * "the scan found nothing" map to different rungs ([NetworkState.Unknown] vs [NetworkState.Offline])
     * and a null would fuse them — the §1.1 class of bug, one level down.
     */
    internal sealed interface LinkScan {
        /** The first up, non-loopback interface. */
        data class Up(
            val iface: String,
        ) : LinkScan

        /** The scan succeeded and nothing non-loopback is up. */
        data object NoLink : LinkScan

        /** `getifaddrs` failed (or named nothing usable) — no answer either way. */
        data object Unavailable : LinkScan
    }

    /**
     * Outcome of scanning one netlink reply chunk: the best [route] found in it, plus whether the dump
     * has ended. [End] vs [More] replaces a `done: Boolean` so the terminator is a state, not a flag.
     */
    internal sealed interface ChunkScan {
        val route: DefaultRoute

        /** More reply chunks may follow (no terminator seen yet). */
        data class More(
            override val route: DefaultRoute,
        ) : ChunkScan

        /** The answer ended (a lookup's route, `NLMSG_DONE`, `NLMSG_ERROR`) — stop reading. */
        data class End(
            override val route: DefaultRoute,
        ) : ChunkScan
    }

    /** Which question a route message answers: a dump lists every table, and only one table of a host is what its traffic uses. */
    internal enum class RouteQuestion(
        /** What the request carries as its `nlmsg_seq` and the kernel repeats in every message of the answer. Each is asked once on a socket. */
        val sequence: UInt,
    ) {
        /** The kernel's own choice for one IPv4 address, by its rules and tables: a default route of any table is the one in use. */
        LookupV4(1u),

        /** [LookupV4] for an IPv6 address. */
        LookupV6(2u),

        /** Every route there is: only the main table's say what traffic without a rule of its own uses. */
        Dump(3u),
    }

    /** What a wait for the netlink socket, or for [close]'s wake-up, came to. */
    internal enum class Waited {
        /** The netlink socket has something to read. */
        Readable,

        /** A signal ended the wait: wait again. */
        Interrupted,

        /** [close] woke the reader, or the wait itself failed: the reader is done. */
        Ended,
    }

    companion object {
        // The full multicast set the rung contract needs. Link + v4/v6 ifaddr wake us for interface and
        // address changes; the ROUTE groups are load-bearing (see the class KDoc): the default route alone
        // decides LinkLocal vs Routable, and `ip route del default` — or DHCP installing the default route
        // after the address is already configured — emits ONLY a route message.
        private val NETLINK_GROUPS: UInt =
            (RTMGRP_LINK or RTMGRP_IPV4_IFADDR or RTMGRP_IPV6_IFADDR or RTMGRP_IPV4_ROUTE or RTMGRP_IPV6_ROUTE)
                .toUInt()

        /** How many messages one look answers at the most: a storm that never pauses is still reported while it lasts. */
        internal const val MESSAGES_AT_ONCE = 256

        /**
         * The reader: waits, reads the delivery and answers it with ONE [resolve], while [isActive]. It is a function of its calls so that a test
         * drives the loop itself with a script for the waits and the reads.
         *
         * A read that fails with `EAGAIN` or `EINTR` is no delivery. `ENOBUFS` is not a dead socket: the kernel dropped notifications because
         * the socket's kernel receive queue (SO_RCVBUF, not the 4096-byte scratch buffer) overflowed before it was drained (netlink(7)
         * "reliable transmission"), likelier now that the route groups multiply the event rate. Dropped messages cost nothing, because they are
         * never parsed: any wake-up triggers one full re-resolution, which observes whatever end state the dropped burst left behind. So it
         * resolves and listens on; anything else (0 = closed, other errors) ends the reader. A link that comes up sends dozens of messages at
         * once: they are read together ([readWhatWaits]) and answered by one look.
         */
        internal inline fun listenWhile(
            isActive: () -> Boolean,
            wait: () -> Waited,
            receive: () -> Long,
            receiveErrno: () -> Int,
            resolve: () -> Unit,
        ) {
            while (isActive()) {
                when (wait()) {
                    Waited.Interrupted -> continue
                    Waited.Ended -> break
                    Waited.Readable -> Unit
                }
                val n = receive()
                if (n < 0L && (receiveErrno() == EAGAIN || receiveErrno() == EINTR)) continue
                if (n == 0L || (n < 0L && receiveErrno() != ENOBUFS)) break
                readWhatWaits(receive)
                resolve()
            }
        }

        /** Calls [receive] while it answers a message, [MESSAGES_AT_ONCE] times at the most. What ends it, the reader's next wait meets again. */
        internal inline fun readWhatWaits(receive: () -> Long) {
            var read = 1
            while (read < MESSAGES_AT_ONCE && receive() > 0L) read++
        }

        private fun createNetlinkSocket(): Int =
            memScoped {
                val fd = socket(AF_NETLINK, SOCK_DGRAM or SOCK_CLOEXEC, NETLINK_ROUTE)
                if (fd < 0) return -1

                val addr = alloc<sockaddr_nl>()
                addr.nl_family = AF_NETLINK.toUShort()
                addr.nl_pid = 0u
                addr.nl_groups = NETLINK_GROUPS

                val bindResult = nm_netlink_bind(fd, addr.ptr)
                if (bindResult < 0) {
                    close(fd)
                    return -1
                }
                fd
            }

        /**
         * Pure mapper from the resolved [PrimaryLink] to a [NetworkState] — the Linux rung table of
         * RFC_NETWORK_REACHABILITY §4, unit-testable with no kernel at all.
         *
         * | [PrimaryLink] | Result |
         * |---|---|
         * | [Routed][PrimaryLink.Routed] | `Routable(id, Unobserved)` |
         * | [Unrouted][PrimaryLink.Unrouted] | [NetworkState.LinkLocal] — the §1.1 fix |
         * | [NoLink][PrimaryLink.NoLink] | [NetworkState.Offline] |
         * | [Undetermined][PrimaryLink.Undetermined] | [NetworkState.Unknown] — never a silent "offline" |
         *
         * [InternetAccess.Unobserved] is unconditional: the kernel has no reachability verdict to give,
         * and [capability] declares [ReachResolution.RouteOnly] so no consumer waits for one.
         */
        internal fun linuxNetworkState(link: PrimaryLink): NetworkState =
            when (link) {
                is PrimaryLink.Routed -> NetworkState.Routable(link.id, InternetAccess.Unobserved)
                is PrimaryLink.Unrouted -> NetworkState.LinkLocal(link.id)
                PrimaryLink.NoLink -> NetworkState.Offline
                PrimaryLink.Undetermined -> NetworkState.Unknown
            }

        /** Resolve the current [NetworkState] from the kernel: [primaryLink] through [linuxNetworkState]. */
        internal fun resolveNetworkState(): NetworkState = linuxNetworkState(primaryLink())

        /**
         * Route-aware primary-link identity — the Linux answer to Apple's `NWPathMonitor` primary
         * interface, built from the kernel facts this monitor already has access to (the kernel tier;
         * the framework-level richness Android adds — authoritative cellular, metered, validated — lives
         * in NetworkManager/D-Bus, not the kernel Android and desktop Linux share):
         *
         * 1. **Which link** = the *default-route* interface. Primary source is netlink `RTM_GETROUTE`
         *    ([queryDefaultRoute]): the route the kernel picks for an address nothing names, by its rules and
         *    tables, else the main table's default route — it is the kernel's own answer, works inside
         *    network namespaces/containers where `/proc/net/route` may be unpopulated, and covers IPv4
         *    **and** IPv6 (the `/proc/net/route` text file is IPv4-only). Falls back — only when netlink
         *    is unavailable (a sandbox restricting `NETLINK_ROUTE`) — to parsing `/proc/net/route`
         *    (IPv4, destination `00000000`, RTF_UP, lowest metric), then `/proc/net/ipv6_route` (IPv6,
         *    destination `::/0`, RTF_UP, lowest metric, so an IPv6-only host is still route-aware), then
         *    to the first up, non-loopback interface from the `getifaddrs` scan. Not a guess: it is what
         *    actually carries
         *    new connections, so with bridges/containers up (`docker0`, `br-*`) it still picks the real
         *    uplink.
         * 2. **What kind** = classified from `/sys/class/net/<iface>/`: a `wireless`/`phy80211` entry ⇒
         *    [NetworkKind.Wifi]; a `tun_flags` entry ⇒ [NetworkKind.Vpn]; a `wwan`/`rmnet`/`ppp` name ⇒
         *    [NetworkKind.Cellular]; ARPHRD type 1 ⇒ [NetworkKind.Ethernet]; else [NetworkKind.Other].
         * 3. **Which handle** = the OS interface index — the stable per-link discriminator QUIC
         *    auto-migration reacts to (the netlink path already yields the index; the text/scan fallbacks
         *    resolve it with `if_nametoindex`).
         *
         * [PrimaryLink.NoLink] when nothing qualifies — and [PrimaryLink.Routed] vs
         * [PrimaryLink.Unrouted] records *which* of the tiers above answered, because that is exactly the
         * `Routable`-vs-`LinkLocal` distinction [linuxNetworkState] needs and the pre-RFC
         * `NetworkId`-only return threw away.
         */
        internal fun primaryLink(): PrimaryLink {
            // Authoritative kernel query first (netns/container-safe, IPv4+IPv6).
            when (val route = queryDefaultRoute()) {
                is DefaultRoute.Via -> return PrimaryLink.Routed(NetworkId.Link(classifyOif(route.oif), route.oif.value))
                DefaultRoute.None -> Unit // no kernel default route — fall through to the /proc + scan fallbacks
            }
            return primaryLinkFromProcFallback()
        }

        /**
         * Route-aware primary-link **identity** — [primaryLink] with the reason dropped. Kept as its own
         * function because the netns integration harness and the transport layer both want just the
         * identity, and [PrimaryLink.id] gives it without a `when`.
         */
        internal fun primaryNetworkId(): NetworkId = primaryLink().id

        /**
         * The non-netlink fallback tier of [primaryLink], split out so it is directly reachable by
         * the netns integration harness (`test-harness/netns`). netlink is available on any normal test
         * host, so [queryDefaultRoute] short-circuits and this branch would otherwise never execute at
         * runtime — the harness calls it directly against a namespace's real `/proc` + `/sys` to prove it.
         *
         * Resolves the default-route interface from the IPv4 `/proc/net/route` text table, then its IPv6
         * companion `/proc/net/ipv6_route` (so an IPv6-only host stays route-aware) — either of which is
         * a [PrimaryLink.Routed]. Only if neither names a route does it fall back to the first up
         * non-loopback interface from the `getifaddrs` scan, which is [PrimaryLink.Unrouted]: a link with
         * no default route behind it. Kind comes from `/sys/class/net` in every case.
         */
        internal fun primaryLinkFromProcFallback(): PrimaryLink {
            val routedIface =
                readFileOrNull("/proc/net/route")?.let { parseDefaultRouteInterface(it) }
                    ?: readFileOrNull("/proc/net/ipv6_route")?.let { parseDefaultRouteInterfaceV6(it) }
            if (routedIface != null) {
                return when (val id = linkIdFor(routedIface)) {
                    NetworkId.Unidentified -> PrimaryLink.Undetermined // named a route we cannot resolve
                    else -> PrimaryLink.Routed(id)
                }
            }
            return when (val scan = scanFirstUpNonLoopbackInterface()) {
                is LinkScan.Up ->
                    when (val id = linkIdFor(scan.iface)) {
                        NetworkId.Unidentified -> PrimaryLink.Undetermined
                        else -> PrimaryLink.Unrouted(id)
                    }
                LinkScan.NoLink -> PrimaryLink.NoLink
                LinkScan.Unavailable -> PrimaryLink.Undetermined
            }
        }

        /** [primaryLinkFromProcFallback]'s identity, for the netns harness that only wants the [NetworkId]. */
        internal fun primaryNetworkIdFromProcFallback(): NetworkId = primaryLinkFromProcFallback().id

        /** Typed identity of a named interface: its OS index plus `/sys`-derived kind, or Unidentified. */
        private fun linkIdFor(iface: String): NetworkId {
            val idx = if_nametoindex(iface).toLong()
            if (idx <= 0L) return NetworkId.Unidentified
            return NetworkId.Link(classifyLinkKind(iface), idx)
        }

        /** Classify the interface behind an OS index, keeping a diagnostic name when it can't be resolved. */
        private fun classifyOif(oif: InterfaceIndex): NetworkKind {
            val name = interfaceName(oif)
            return if (name != null) classifyLinkKind(name) else NetworkKind.Other("if${oif.value}")
        }

        /**
         * Parse the default-route interface from `/proc/net/route` text (pure — unit-tested): the row
         * whose Destination is `00000000` (0.0.0.0/0) with RTF_UP set, choosing the lowest metric when
         * several exist. Columns: `Iface Destination Gateway Flags RefCnt Use Metric Mask ...`.
         */
        internal fun parseDefaultRouteInterface(routeTable: String): String? =
            routeTable
                .lineSequence()
                .drop(1) // header row
                .mapNotNull { line ->
                    val cols = line.trim().split(WHITESPACE)
                    if (cols.size < 8) return@mapNotNull null
                    val flags = cols[3].toIntOrNull(16) ?: 0
                    if (cols[1] != "00000000" || (flags and RTF_UP_FLAG) == 0) return@mapNotNull null
                    cols[0] to (cols[6].toIntOrNull() ?: Int.MAX_VALUE)
                }.minByOrNull { it.second }
                ?.first

        /**
         * Parse the default-route interface from `/proc/net/ipv6_route` text (pure — unit-tested): the
         * IPv6 companion to [parseDefaultRouteInterface]. The authoritative netlink `RTM_GETROUTE` dump
         * already covers IPv6, so this only matters as a fallback when netlink is unavailable on an
         * IPv6-only host. Unlike `/proc/net/route` this file has **no header row**, every field is hex,
         * and the interface name is the **last** column. Columns:
         * `destNetwork(32) destPrefixLen(2) srcNetwork(32) srcPrefixLen(2) nextHop(32) metric(8) refcnt(8) use(8) flags(8) iface`.
         *
         * A default route is `::/0` — an all-zero 128-bit destination with prefix length `00` — that is
         * RTF_UP and **not** RTF_REJECT (systemd installs an `unreachable default dev lo` reject entry
         * whose destination is also `::/0`; without the reject filter the fallback would pick `lo`).
         * Lowest metric wins, matching the IPv4 parser. Flags/metric are read as [Long] because the
         * 32-bit hex fields can set the high bit (e.g. RTF_LOCAL `0x80000000`), which an [Int] parse rejects.
         */
        internal fun parseDefaultRouteInterfaceV6(routeTable: String): String? =
            routeTable
                .lineSequence()
                .mapNotNull { line ->
                    val cols = line.trim().split(WHITESPACE)
                    if (cols.size < 10) return@mapNotNull null
                    val isDefault = cols[0] == V6_ANY_ADDR && cols[1] == "00"
                    val flags = cols[8].toLongOrNull(16) ?: 0L
                    val usable = (flags and RTF_UP_FLAG.toLong()) != 0L && (flags and RTF_REJECT_FLAG) == 0L
                    if (!isDefault || !usable) return@mapNotNull null
                    cols[9] to (cols[5].toLongOrNull(16) ?: Long.MAX_VALUE)
                }.minByOrNull { it.second }
                ?.first

        /**
         * First up, non-loopback interface from `getifaddrs` — the fallback when there is no default
         * route, and the sole source of "is there any link at all".
         *
         * Returns a [LinkScan] rather than a `String?` so a failed `getifaddrs` ([LinkScan.Unavailable] →
         * [NetworkState.Unknown]) stays distinguishable from a successful scan that found nothing
         * ([LinkScan.NoLink] → [NetworkState.Offline]). Reporting a host as offline because the syscall
         * failed is the mistake this whole RFC is about.
         */
        private fun scanFirstUpNonLoopbackInterface(): LinkScan =
            memScoped {
                val ifaddrsPtr = allocPointerTo<ifaddrs>()
                if (getifaddrs(ifaddrsPtr.ptr) != 0) return LinkScan.Unavailable

                var current = ifaddrsPtr.value
                var name: String? = null
                while (current != null) {
                    val flags = current.pointed.ifa_flags.toInt()
                    if ((flags and IFF_UP) != 0 && (flags and IFF_LOOPBACK) == 0) {
                        name = current.pointed.ifa_name?.toKString()
                        if (!name.isNullOrEmpty()) break
                    }
                    current = current.pointed.ifa_next
                }
                freeifaddrs(ifaddrsPtr.value)
                val iface = name?.takeIf { it.isNotEmpty() }
                if (iface != null) LinkScan.Up(iface) else LinkScan.NoLink
            }

        /**
         * Classify a link kind from the kernel's `/sys/class/net/<iface>/` view (see [primaryNetworkId]).
         *
         * Shared with [listNetworkInterfaces] — which lives in this module for exactly that reason
         * — so an ICE host candidate and the primary link agree on what kind of network they are on.
         * Takes the interface *name* because that is the sysfs key: the index path
         * ([classifyOif]) resolves a name via `if_indextoname` before it can get here.
         */
        internal fun classifyLinkKind(iface: String): NetworkKind {
            val base = "/sys/class/net/$iface"
            return classifyLinkKind(
                iface = iface,
                hasWireless = access("$base/wireless", F_OK) == 0 || access("$base/phy80211", F_OK) == 0,
                hasTunFlags = access("$base/tun_flags", F_OK) == 0,
                arphrdType = readFileOrNull("$base/type")?.trim()?.toIntOrNull(),
            )
        }

        /**
         * Pure link-kind classification from the `/sys/class/net/<iface>/` facts (unit-tested): a
         * `wireless`/`phy80211` entry ([hasWireless]) ⇒ [NetworkKind.Wifi]; a `tun_flags` entry
         * ([hasTunFlags]) ⇒ [NetworkKind.Vpn]; a `wwan`/`rmnet`/`ppp` name ⇒ [NetworkKind.Cellular];
         * ARPHRD [arphrdType] 1 (`ARPHRD_ETHER`) ⇒ [NetworkKind.Ethernet]; else diagnostic
         * [NetworkKind.Other]. Wi-Fi wins over the Ethernet ARPHRD type (a Wi-Fi NIC also reports
         * `ARPHRD_ETHER`), and the tunnel check precedes the cellular name check.
         */
        internal fun classifyLinkKind(
            iface: String,
            hasWireless: Boolean,
            hasTunFlags: Boolean,
            arphrdType: Int?,
        ): NetworkKind =
            when {
                hasWireless -> NetworkKind.Wifi
                hasTunFlags -> NetworkKind.Vpn()
                iface.startsWith("wwan") || iface.startsWith("rmnet") || iface.startsWith("ppp") -> NetworkKind.Cellular
                arphrdType == ARPHRD_ETHER -> NetworkKind.Ethernet
                else -> NetworkKind.Other(iface)
            }

        /** Resolve an OS interface index to its name via `if_indextoname`, or null. */
        private fun interfaceName(index: InterfaceIndex): String? =
            memScoped {
                val buf = allocArray<ByteVar>(IF_NAMESIZE)
                if_indextoname(index.value.toUInt(), buf)
                    ?.toKString()
                    ?.takeIf { it.isNotEmpty() }
            }

        /**
         * The default route new connections take, or [DefaultRoute.None] if there is none / on any error, asked on a short-lived
         * `NETLINK_ROUTE` socket.
         *
         * First the kernel is asked which route it picks for an address of a documentation network, IPv4 and IPv6 (`RTM_F_FIB_MATCH`:
         * the answer is the route itself, with its prefix and metric; nothing is sent to the address). That follows the host's rules, so
         * a VPN whose route is in a table of its own is found, and a table only some source address uses is not. When neither
         * answer is a default route (that network can be a local one), the default routes of the main table are listed.
         */
        private fun queryDefaultRoute(): DefaultRoute =
            memScoped {
                val fd = socket(AF_NETLINK, SOCK_RAW or SOCK_CLOEXEC, NETLINK_ROUTE)
                if (fd < 0) return DefaultRoute.None
                try {
                    // Bound the blocking recv. On a sandboxed host (e.g. a CI runner that restricts
                    // netlink via seccomp/AppArmor) send() can succeed while no reply ever arrives, and
                    // an untimed recv() would hang forever; likewise a mis-detected NLMSG_DONE would
                    // block waiting for a message that never comes. SO_RCVTIMEO + an iteration guard
                    // degrade both to "no route → fall back to /proc/net/route" instead of a hang.
                    val tv = alloc<timeval>()
                    tv.tv_sec = 0.convert()
                    tv.tv_usec = RECV_TIMEOUT_USEC.convert()
                    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, tv.ptr, sizeOf<timeval>().convert())

                    val v4 = lookUp(fd, AF_INET, SOME_ADDRESS_V4)
                    val v6 = lookUp(fd, AF_INET6, SOME_ADDRESS_V6)
                    when (val picked = lowerMetric(v4, v6)) {
                        is DefaultRoute.Via -> picked
                        DefaultRoute.None -> mainTableDefaultRoute(fd)
                    }
                } finally {
                    close(fd)
                }
            }

        /** The route the kernel picks for [address], the 32-bit words of an address of [family] in host order, if it is a default route. */
        private fun lookUp(
            fd: Int,
            family: Int,
            address: UIntArray,
        ): DefaultRoute =
            memScoped {
                val addressLen = address.size * UInt.SIZE_BYTES
                val len = NLMSGHDR_SIZE + RTMSG_SIZE + RTATTR_SIZE + addressLen
                val asked = if (family == AF_INET) RouteQuestion.LookupV4 else RouteQuestion.LookupV6
                val req = routeRequest(len, NLM_F_REQUEST, family, asked)
                req[NLMSGHDR_SIZE + 1] = (addressLen * 8).toByte() // rtm_dst_len
                putU32(req, NLMSGHDR_SIZE + 8, RTM_F_FIB_MATCH) // rtm_flags
                val attr = NLMSGHDR_SIZE + RTMSG_SIZE
                putU16(req, attr, (RTATTR_SIZE + addressLen).toUShort())
                putU16(req, attr + 2, RTA_DST.toUShort())
                address.forEachIndexed { i, word -> putU32(req, attr + RTATTR_SIZE + i * UInt.SIZE_BYTES, htonl(word)) }
                if (send(fd, req, len.convert(), MSG_NOSIGNAL) < 0) return DefaultRoute.None
                answerOf(fd, asked)
            }

        /**
         * The lowest-metric default route of the main table, IPv4 or IPv6, from a dump (`AF_UNSPEC`).
         */
        private fun mainTableDefaultRoute(fd: Int): DefaultRoute =
            memScoped {
                val reqLen = NLMSGHDR_SIZE + RTMSG_SIZE
                val req = routeRequest(reqLen, NLM_F_REQUEST or NLM_F_DUMP, AF_UNSPEC, RouteQuestion.Dump)
                if (send(fd, req, reqLen.convert(), MSG_NOSIGNAL) < 0) return DefaultRoute.None
                answerOf(fd, RouteQuestion.Dump)
            }

        /** What the kernel answers on [fd] to [question], which was sent there. */
        private fun answerOf(
            fd: Int,
            question: RouteQuestion,
        ): DefaultRoute =
            memScoped {
                val reply = allocArray<ByteVar>(REPLY_BYTES)
                val sender = alloc<UIntVar>()
                foldAnswer(question, reply, { nm_netlink_recv(fd, reply, REPLY_BYTES, sender.ptr) }, { sender.value })
            }

        /**
         * The lowest-metric default route in the answer to [question]. An answer can span several datagrams, so their winners are folded
         * until it ends: [receive] puts the next one in [reply] and says its length, and [sender] who sent it. The kernel's port id is
         * [KERNEL]; what any other process sent says nothing of the routes, nor does the late answer to a question asked before
         * ([scanDefaultRoutes] passes over it). A function of its calls so that a test scripts the socket.
         */
        internal inline fun foldAnswer(
            question: RouteQuestion,
            reply: CPointer<ByteVar>,
            receive: () -> Int,
            sender: () -> UInt,
        ): DefaultRoute {
            var best: DefaultRoute = DefaultRoute.None
            var iterations = 0
            while (iterations++ < MAX_RECV_ITERATIONS) {
                val n = receive()
                if (n <= 0) break // timeout (EAGAIN), peer EOF, or error — stop, use what we have
                if (sender() != KERNEL) continue
                val scan = scanDefaultRoutes(reply, n, question)
                best = lowerMetric(best, scan.route)
                if (scan is ChunkScan.End) break
            }
            return best
        }

        /** An `RTM_GETROUTE` of [len] bytes for [family] with [flags], zero after its headers' set fields. */
        private fun MemScope.routeRequest(
            len: Int,
            flags: Int,
            family: Int,
            question: RouteQuestion,
        ): CPointer<ByteVar> {
            val req = allocArray<ByteVar>(len)
            for (i in 0 until len) req[i] = 0
            putU32(req, 0, len.toUInt()) // nlmsg_len
            putU16(req, 4, RTM_GETROUTE.toUShort()) // nlmsg_type
            putU16(req, 6, flags.toUShort()) // nlmsg_flags
            putU32(req, 8, question.sequence) // nlmsg_seq
            req[NLMSGHDR_SIZE] = family.toByte() // rtm_family
            return req
        }

        /** The lower-metric of two [DefaultRoute]s ([DefaultRoute.None] acts as "no route" / +∞ metric). */
        internal fun lowerMetric(
            a: DefaultRoute,
            b: DefaultRoute,
        ): DefaultRoute =
            when {
                a is DefaultRoute.Via && b is DefaultRoute.Via -> if (b.metric < a.metric) b else a
                b is DefaultRoute.Via -> b
                else -> a
            }

        /**
         * Pure walk of a netlink `RTM_GETROUTE` reply buffer (unit-tested): the lowest-metric default
         * route (unicast; of the main table when [question] is a dump) in this chunk, wrapped in [ChunkScan.End] when the answer's
         * last message was seen (a lookup's one route, an `NLMSG_DONE`, an `NLMSG_ERROR`), else [ChunkScan.More]. A message that carries
         * another sequence than [question]'s answers another request and is passed over. Manual struct offsets
         * because cinterop does not expose the `NLMSG_*`/`RTA_*` macros: `nlmsghdr` is 16 bytes, `rtmsg`
         * 12, each `rtattr` a 4-byte header, all `NLMSG_ALIGNTO`/`RTA_ALIGNTO`-aligned to 4. Fields are
         * host byte order (netlink), read directly through the pointer.
         */
        internal fun scanDefaultRoutes(
            buf: CPointer<ByteVar>,
            len: Int,
            question: RouteQuestion,
        ): ChunkScan {
            var offset = 0
            var best: DefaultRoute = DefaultRoute.None
            while (offset + NLMSGHDR_SIZE <= len) {
                val nlmsgLen = getU32(buf, offset).toInt()
                val nlmsgType = getU16(buf, offset + 4).toInt()
                if (nlmsgLen < NLMSGHDR_SIZE || offset + nlmsgLen > len) break
                if (getU32(buf, offset + 8) != question.sequence) {
                    offset += align4(nlmsgLen)
                    continue
                }
                if (nlmsgType == NLMSG_DONE || nlmsgType == NLMSG_ERROR) return ChunkScan.End(best)
                if (nlmsgType == RTM_NEWROUTE.toInt()) {
                    val rtmOff = offset + NLMSGHDR_SIZE
                    val dstLen = getU8(buf, rtmOff + 1)
                    // Main is below 256, so the byte in the header names it; a table above that has 252 (compat) there.
                    val table = getU8(buf, rtmOff + 4)
                    val rtmType = getU8(buf, rtmOff + 7)
                    val inUse =
                        when (question) {
                            // Some VPNs lay two halves (0.0.0.0/1 and 128.0.0.0/1) over the default route instead of replacing it.
                            RouteQuestion.LookupV4, RouteQuestion.LookupV6 -> dstLen <= 1
                            RouteQuestion.Dump -> dstLen == 0 && table == RT_TABLE_MAIN
                        }
                    if (inUse && rtmType == RTN_UNICAST.toInt()) {
                        best = lowerMetric(best, parseRouteAttrs(buf, rtmOff + RTMSG_SIZE, offset + nlmsgLen))
                    }
                    if (question != RouteQuestion.Dump) return ChunkScan.End(best)
                }
                offset += align4(nlmsgLen)
            }
            return ChunkScan.More(best)
        }

        /**
         * Parse a route message's rtattrs in `[start, end)` into a [DefaultRoute]: [DefaultRoute.Via]
         * when an `RTA_OIF` is present (its `RTA_PRIORITY`, or 0 if absent = kernel default), else
         * [DefaultRoute.None]. `oif == 0` is the natural "no RTA_OIF yet" scratch value — a real OS
         * interface index is always ≥ 1 — and never escapes as state (it becomes [DefaultRoute.None]).
         */
        private fun parseRouteAttrs(
            buf: CPointer<ByteVar>,
            start: Int,
            end: Int,
        ): DefaultRoute {
            var oif = 0
            var metric = 0
            var attrOff = start
            while (attrOff + RTATTR_SIZE <= end) {
                val rtaLen = getU16(buf, attrOff).toInt()
                val rtaType = getU16(buf, attrOff + 2).toInt()
                if (rtaLen < RTATTR_SIZE || attrOff + rtaLen > end) break
                val payloadOff = attrOff + RTATTR_SIZE
                if (payloadOff + 4 <= end) {
                    when (rtaType) {
                        RTA_OIF -> oif = getU32(buf, payloadOff).toInt()
                        RTA_PRIORITY -> metric = getU32(buf, payloadOff).toInt()
                    }
                }
                attrOff += align4(rtaLen)
            }
            return if (oif > 0) DefaultRoute.Via(InterfaceIndex(oif.toLong()), metric) else DefaultRoute.None
        }

        private fun align4(v: Int): Int = (v + 3) and 3.inv()

        private fun getU8(
            p: CPointer<ByteVar>,
            off: Int,
        ): Int = p[off].toUByte().toInt()

        private fun getU16(
            p: CPointer<ByteVar>,
            off: Int,
        ): Int =
            (p + off)!!
                .reinterpret<UShortVar>()
                .pointed.value
                .toInt()

        private fun getU32(
            p: CPointer<ByteVar>,
            off: Int,
        ): UInt = (p + off)!!.reinterpret<UIntVar>().pointed.value

        private fun putU16(
            p: CPointer<ByteVar>,
            off: Int,
            value: UShort,
        ) {
            (p + off)!!.reinterpret<UShortVar>().pointed.value = value
        }

        private fun putU32(
            p: CPointer<ByteVar>,
            off: Int,
            value: UInt,
        ) {
            (p + off)!!.reinterpret<UIntVar>().pointed.value = value
        }

        private const val NLMSGHDR_SIZE = 16
        private const val RTMSG_SIZE = 12
        private const val RTATTR_SIZE = 4
        private const val IF_NAMESIZE = 16

        // Scratch for the notification recv loop. Its size does not bound anything we parse — a
        // wake-up is the whole signal, the message body is discarded — so one page is ample.
        private const val SCRATCH_BYTES = 4096

        // Netlink recv guards (see queryDefaultRoute): a real RTM_GETROUTE reply lands in microseconds,
        // so 250ms is generous; the iteration cap bounds even a pathological stream of non-terminating
        // messages. Both exist only to make a restricted/misbehaving netlink socket non-hanging.
        private const val RECV_TIMEOUT_USEC = 250_000
        internal const val MAX_RECV_ITERATIONS = 64

        /** The kernel's own netlink port id (netlink(7)). */
        internal const val KERNEL = 0u

        // Frozen Linux UAPI attribute types (enum rtattr_type_t in <linux/rtnetlink.h>). cinterop turns
        // that *named* enum into a Kotlin enum class, so the entries aren't usable as `when` constants;
        // these values are part of the stable kernel ABI and never change.
        private const val RTA_DST = 1
        private const val RTA_OIF = 4
        private const val RTA_PRIORITY = 6

        // Frozen too: the main routing table, and "answer with the route that matched" (linux/rtnetlink.h; kernels 4.13 and newer).
        private const val RT_TABLE_MAIN = 254
        private const val RTM_F_FIB_MATCH = 0x2000u

        private const val REPLY_BYTES = 8192

        /** 203.0.113.1 (RFC 5737) and 2001:db8:ffff::1 (RFC 3849): documentation addresses, so no route is made for them alone. */
        private val SOME_ADDRESS_V4 = uintArrayOf(0xcb007101u)
        private val SOME_ADDRESS_V6 = uintArrayOf(0x20010db8u, 0xffff0000u, 0u, 1u)

        /** Read a small `/proc` or `/sys` file into a native buffer and return its text, or null on any error. */
        private fun readFileOrNull(path: String): String? =
            memScoped {
                val fd = open(path, O_RDONLY or O_CLOEXEC)
                if (fd < 0) return null
                try {
                    val cap = 16384
                    val buf = allocArray<ByteVar>(cap)
                    val n = read(fd, buf, (cap - 1).convert()).toInt()
                    if (n < 0) return null
                    buf[n] = 0
                    buf.toKString()
                } finally {
                    close(fd)
                }
            }

        private val WHITESPACE = Regex("""\s+""")
        private const val RTF_UP_FLAG = 0x0001

        // /proc/net/ipv6_route default-route matching (see parseDefaultRouteInterfaceV6): RTF_REJECT
        // (0x0200) marks systemd's `unreachable default dev lo` entry, which must not win the fallback;
        // V6_ANY_ADDR is the 128-bit all-zero destination (::) that, with prefix length 0, is ::/0.
        private const val RTF_REJECT_FLAG = 0x0200L
        private const val V6_ANY_ADDR = "00000000000000000000000000000000"
        private const val ARPHRD_ETHER = 1
    }
}

/** Creates a Linux [NetworkMonitor] using netlink sockets (event-driven). */
fun NetworkMonitor.Companion.create(): NetworkMonitor = LinuxNetworkMonitor()
