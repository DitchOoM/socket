@file:Suppress("unused") // Loaded at runtime via multi-release JAR (META-INF/versions/21)

package com.ditchoom.network

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.foreign.ValueLayout.JAVA_SHORT
import java.lang.invoke.MethodHandle
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException

/**
 * FFM (Java 21+ Foreign Function & Memory) bindings to the handful of libc
 * routing-socket calls the reactive desktop-JVM [NetworkMonitor] needs.
 *
 * Only `socket`/`bind`/`recv`/`poll`/`pipe`/`write`/`close` (and `fcntl`, for close-on-exec) are bound. The actual availability check
 * is done with the portable JDK [NetworkInterface] API — FFM is used *solely* to
 * block until the kernel signals a routing change (Linux netlink / macOS PF_ROUTE),
 * exactly mirroring the Linux Kotlin/Native [LinuxNetworkMonitor] hybrid approach.
 */
internal object Libc {
    /** Linux takes the close-on-exec flag on `socket` and `pipe2`; Darwin takes none, so a descriptor is put under it right after. */
    private val onLinux =
        System
            .getProperty("os.name")
            .orEmpty()
            .lowercase()
            .contains("linux")

    private val linker: Linker = Linker.nativeLinker()
    private val lookup = linker.defaultLookup()

    private fun handle(
        name: String,
        desc: FunctionDescriptor,
    ): MethodHandle =
        linker.downcallHandle(
            lookup.find(name).orElseThrow { UnsatisfiedLinkError("libc symbol not found: $name") },
            desc,
        )

    private val hSocket = handle("socket", FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT))
    private val hFcntl =
        linker.downcallHandle(
            lookup.find("fcntl").orElseThrow { UnsatisfiedLinkError("libc symbol not found: fcntl") },
            FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT),
            Linker.Option.firstVariadicArg(2),
        )
    private val hBind = handle("bind", FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT))
    private val hClose = handle("close", FunctionDescriptor.of(JAVA_INT, JAVA_INT))
    private val hPipe = handle("pipe", FunctionDescriptor.of(JAVA_INT, ADDRESS))
    private val hPipe2 = if (onLinux) handle("pipe2", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT)) else null
    private val hWrite = handle("write", FunctionDescriptor.of(JAVA_LONG, JAVA_INT, ADDRESS, JAVA_LONG))

    // poll(2) and recv(2) say what happened in errno, which a downcall only returns if it is asked to capture it.
    private val errnoState = Linker.Option.captureStateLayout()
    private val errnoOffset =
        errnoState.byteOffset(
            java.lang.foreign.MemoryLayout.PathElement
                .groupElement("errno"),
        )

    private fun capturing(
        name: String,
        desc: FunctionDescriptor,
    ): MethodHandle =
        linker.downcallHandle(
            lookup.find(name).orElseThrow { UnsatisfiedLinkError("libc symbol not found: $name") },
            desc,
            Linker.Option.captureCallState("errno"),
        )

    private val hPoll = capturing("poll", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, JAVA_INT))
    private val hRecv = capturing("recv", FunctionDescriptor.of(JAVA_LONG, JAVA_INT, ADDRESS, JAVA_LONG, JAVA_INT))

    init {
        // The accessors of the layouts the monitors read and write through: the JDK builds each at its first use, under a cache every
        // thread of the process shares, so it is built here and not where a monitor runs beside a loop.
        Arena.ofConfined().use { arena ->
            val room = arena.allocate(JAVA_LONG)
            room.set(JAVA_BYTE, 0L, room.get(JAVA_BYTE, 0L))
            room.set(JAVA_SHORT, 0L, room.get(JAVA_SHORT, 0L))
            room.set(JAVA_INT, 0L, room.get(JAVA_INT, 0L))
        }
    }

    /** A segment for [poll] and [recv] to capture `errno` into. */
    fun allocateErrnoCapture(arena: Arena): MemorySegment = arena.allocate(errnoState)

    /** What the last [poll] or [recv] on [capture] left in `errno`. */
    fun errno(capture: MemorySegment): Int = capture.get(JAVA_INT, errnoOffset)

    /** Blocks until one of the `struct pollfd`s in [fds] is ready or [timeoutMillis] passes (-1: never). */
    fun poll(
        capture: MemorySegment,
        fds: MemorySegment,
        count: Long,
        timeoutMillis: Int,
    ): Int = hPoll.invokeExact(capture, fds, count, timeoutMillis) as Int

    /**
     * Creates a pipe into the two ints at [ends] (read end first), neither end for a program this process starts (close-on-exec):
     * one that got them would hold the pipe open, and the reader's wake-up with it, after this process closed its ends.
     */
    fun pipe(ends: MemorySegment): Int {
        if (hPipe2 != null) return hPipe2.invokeExact(ends, O_CLOEXEC) as Int
        if ((hPipe.invokeExact(ends) as Int) < 0) return -1
        closeOnExec(ends.get(JAVA_INT, 0))
        closeOnExec(ends.get(JAVA_INT, JAVA_INT.byteSize()))
        return 0
    }

    /** Puts [fd] under close-on-exec (`fcntl(fd, F_SETFD, FD_CLOEXEC)`). */
    private fun closeOnExec(fd: Int) {
        hFcntl.invokeExact(fd, F_SETFD, FD_CLOEXEC) as Int
    }

    fun write(
        fd: Int,
        buf: MemorySegment,
        len: Long,
    ): Long = hWrite.invokeExact(fd, buf, len) as Long

    const val EINTR = 4
    private const val F_SETFD = 2
    private const val FD_CLOEXEC = 1
    private const val O_CLOEXEC = 0x80000
    private const val SOCK_CLOEXEC = 0x80000

    /** A socket that is not for a program this process starts (close-on-exec): `SOCK_CLOEXEC` where the system has it, else set at once. */
    fun socket(
        domain: Int,
        type: Int,
        protocol: Int,
    ): Int {
        val fd = hSocket.invokeExact(domain, if (onLinux) type or SOCK_CLOEXEC else type, protocol) as Int
        if (fd >= 0 && !onLinux) closeOnExec(fd)
        return fd
    }

    fun bind(
        fd: Int,
        addr: MemorySegment,
        addrLen: Int,
    ): Int = hBind.invokeExact(fd, addr, addrLen) as Int

    fun recv(
        capture: MemorySegment,
        fd: Int,
        buf: MemorySegment,
        len: Long,
        flags: Int,
    ): Long = hRecv.invokeExact(capture, fd, buf, len, flags) as Long

    fun close(fd: Int): Int = hClose.invokeExact(fd) as Int
}

/** The numbers a system gives the two `recv` errors after which its routing socket goes on. */
@InternalNetworkApi
class PassingErrnos(
    /** `EAGAIN`: another reader, or the kernel itself, took the message back. */
    val nothingThere: Int,
    /** `ENOBUFS`: the socket's queue was full and messages were lost. Told once; the socket works on. */
    val messagesLost: Int,
)

/** What one `recv` on a routing socket says. */
internal enum class RoutingRecv {
    /** Something changed: a message came, or messages were lost, and what they said is read from the host's state either way. */
    Changed,

    /** Nothing was read; wait again. */
    Nothing,

    /** The socket is of no more use. */
    Ended,
}

/** `RTM_MISS` of xnu's bsd/net/route.h: somebody on this host looked up a route, and there is none. */
internal const val DARWIN_RTM_MISS = 7

/**
 * What a `PF_ROUTE` message of [type] says. A lookup that found no route is no change of the network, and the host's own look at it
 * ([resolveJvmNetworkState]) makes one: on a Mac without an IPv6 route each look was answered by a miss, which asked for the next look, for as
 * long as the process lived.
 */
internal fun darwinRoutingMessage(type: Int): RoutingRecv = if (type == DARWIN_RTM_MISS) RoutingRecv.Nothing else RoutingRecv.Changed

/** How many messages one resolution answers at the most: a storm that never pauses is still reported while it lasts. */
internal const val MESSAGES_AT_ONCE = 256

/**
 * Reads what waits on a routing socket after the first message of a wake-up, so that a burst (a link that comes up sends dozens of
 * messages at once) is answered by one look at the network and not one per message. [queued] says whether another message is queued (the
 * next [receive] then does not block), [receive] reads it and answers its length; a closed socket or an error ends the reading, and the
 * reader's next wait meets it again. At most [MESSAGES_AT_ONCE] messages in all.
 */
internal fun readWhatWaits(
    queued: () -> Boolean,
    receive: () -> Long,
) {
    var read = 1
    while (read < MESSAGES_AT_ONCE && queued() && receive() > 0L) read++
}

/** What a `recv` that answered [received] with [errno] says, on a system with these [passing] errors. */
internal fun routingRecv(
    received: Long,
    errno: Int,
    passing: PassingErrnos,
): RoutingRecv =
    when {
        received > 0 -> RoutingRecv.Changed
        received == 0L -> RoutingRecv.Ended
        errno == passing.messagesLost -> RoutingRecv.Changed
        errno == passing.nothingThere || errno == Libc.EINTR -> RoutingRecv.Nothing
        else -> RoutingRecv.Ended
    }

/**
 * Base for the desktop-JVM reactive [NetworkMonitor]s that block on a kernel
 * routing socket via FFM and re-resolve state with [resolveJvmNetworkState].
 *
 * Subclasses only supply the platform routing socket ([openRoutingSocket]); the
 * event loop, threading, and state resolution are shared. The resolution itself lives in
 * `commonJvmMain` as a single `public` function rather than being mirrored here — this compilation is a
 * separate Kotlin module, and a mirrored copy would drift from the original.
 *
 * Lifetime: the recv-loop coroutine owns the native scratch buffer (its own [Arena],
 * closed in `finally` on the coroutine's own thread). It cannot be cancelled mid-downcall, and
 * closing a socket does not wake a thread blocked on it (on Linux a thread parked in `recv` on a
 * descriptor another thread closes stays parked), and `shutdown(2)` is refused by netlink sockets
 * (`ENOTSUP`). So the loop waits in `poll(2)` on the routing socket and on the read end of a pipe, and
 * [close] writes a byte to the pipe: the loop leaves, and the descriptors are closed by whichever of the
 * loop and [close] leaves last, so no descriptor is closed (and its number reused by another thread's
 * `socket()`) while the loop may still name it. The arena is deliberately NOT closed from [close]:
 * closing an arena while a downcall is still using it throws `IllegalStateException: Session is acquired`.
 */
@InternalNetworkApi
abstract class FfmRoutingSocketNetworkMonitor : NetworkMonitor {
    private val _state = MutableStateFlow<NetworkState>(NetworkState.Unknown)
    override val state: StateFlow<NetworkState> = _state.asStateFlow()

    /**
     * One bump per routing-socket wake-up (each successful `recv`, and each report that messages were lost). The kernel batches multiple
     * messages into one datagram, so this counts deliveries, not messages — still a faithful density
     * signal, since a flapping link produces many *deliveries*, and re-resolution frequently folds
     * them to an unchanged [NetworkState] that [state] de-dupes away.
     */
    private val observationRelay = ObservationRelay(_state)
    override val observationCount: StateFlow<Long> = observationRelay.count
    override val observations: Flow<NetworkObservation> = observationRelay.observations

    /**
     * The whole point of the FFM subclasses: a blocking read on a routing socket, not a poll — and
     * [ReachResolution.RouteOnly], because the routing socket says which link carries the default route
     * and nothing at all about whether traffic reaches the internet.
     */
    override val capability: MonitorCapability =
        MonitorCapability(MonitorMechanism.PlatformSignalled, ReachResolution.RouteOnly)

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile
    private var listening: Listening = Listening.None

    /** Whether there is a routing socket to listen on. */
    private sealed interface Listening {
        data object None : Listening

        class Open(
            val descriptors: RoutingDescriptors,
        ) : Listening
    }

    /**
     * The routing socket and the pipe that wakes its reader, closed by whichever of the reader and
     * [beginClose] leaves last.
     */
    private class RoutingDescriptors(
        val route: Int,
        val wakeRead: Int,
        private val wakeWrite: Int,
    ) {
        /** The reader, and [beginClose]'s caller. */
        private val parties = AtomicInteger(2)
        private val closeBegun = AtomicBoolean(false)

        /** Wakes the reader to end, once however often it is called. */
        fun beginClose() {
            if (!closeBegun.compareAndSet(false, true)) return
            Arena.ofConfined().use { arena ->
                val wake = arena.allocate(1)
                wake.set(JAVA_BYTE, 0, 1)
                Libc.write(wakeWrite, wake, 1)
            }
            leave()
        }

        fun leave() {
            if (parties.decrementAndGet() != 0) return
            Libc.close(route)
            Libc.close(wakeRead)
            Libc.close(wakeWrite)
        }
    }

    /**
     * Opens (and binds, if the protocol requires it) the platform routing socket,
     * allocating any transient native memory in its own short-lived [Arena]. Returns
     * the fd, or a negative value on failure.
     */
    protected abstract fun openRoutingSocket(): Int

    /** The errors of `recv` after which the routing socket goes on. */
    protected abstract val passing: PassingErrnos

    /** What the message at the start of [scratch] says: [RoutingRecv.Nothing] for one that tells of no change. */
    internal open fun said(scratch: MemorySegment): RoutingRecv = RoutingRecv.Changed

    protected fun start() {
        // First of all of java.lang.foreign: see com.ditchoom.io.ForeignMemory.
        MemorySegment.NULL.address().let { }
        // A synchronous seed, not the network talking: published without advancing the count.
        observationRelay.publish(resolveJvmNetworkState())
        val route = openRoutingSocket()
        if (route < 0) return
        val open =
            Arena.ofConfined().use { arena ->
                val ends = arena.allocate(2L * JAVA_INT.byteSize())
                if (Libc.pipe(ends) < 0) {
                    Libc.close(route)
                    return
                }
                Listening.Open(RoutingDescriptors(route, ends.get(JAVA_INT, 0), ends.get(JAVA_INT, JAVA_INT.byteSize())))
            }
        listening = open
        val descriptors = open.descriptors
        // ATOMIC: the loop must start even if [close] cancels the scope first, because it is a party to the
        // descriptors and the last party out closes them. (startOwed is :io's, which this module does not depend on.)
        @Suppress("ATOMIC_START")
        scope.launch(start = CoroutineStart.ATOMIC) {
            try {
                // The scratch buffer's arena is owned by THIS coroutine and closed on its
                // own thread once the recv loop ends — never cross-thread from close().
                // The loop has no suspension point, so the coroutine never hops threads.
                Arena.ofConfined().use { arena ->
                    val scratch = arena.allocate(RECV_BUFFER_SIZE.toLong())
                    // Two `struct pollfd { int fd; short events; short revents; }`: the routing socket, then the pipe.
                    val waits = arena.allocate(2 * POLLFD_SIZE)
                    val errno = Libc.allocateErrnoCapture(arena)
                    try {
                        while (isActive) {
                            waits.set(JAVA_INT, 0, descriptors.route)
                            waits.set(JAVA_SHORT, 4, POLLIN)
                            waits.set(JAVA_SHORT, 6, 0)
                            waits.set(JAVA_INT, POLLFD_SIZE, descriptors.wakeRead)
                            waits.set(JAVA_SHORT, POLLFD_SIZE + 4, POLLIN)
                            waits.set(JAVA_SHORT, POLLFD_SIZE + 6, 0)
                            if (Libc.poll(errno, waits, 2, -1) < 0) {
                                if (Libc.errno(errno) == Libc.EINTR) continue
                                break
                            }
                            // [close] wrote to the pipe.
                            if (waits.get(JAVA_SHORT, POLLFD_SIZE + 6).toInt() != 0) break
                            val n = Libc.recv(errno, descriptors.route, scratch, RECV_BUFFER_SIZE.toLong(), 0)
                            val told = if (n > 0L) said(scratch) else routingRecv(n, Libc.errno(errno), passing)
                            when (told) {
                                // The messages that came together are read first, and one call publishes and counts, so the
                                // observation carries the state this delivery resolved to, including a re-resolution that changed nothing.
                                RoutingRecv.Changed -> {
                                    readWhatWaits(
                                        queued = {
                                            waits.set(JAVA_INT, 0, descriptors.route)
                                            waits.set(JAVA_SHORT, 4, POLLIN)
                                            waits.set(JAVA_SHORT, 6, 0)
                                            Libc.poll(errno, waits, 1, 0) > 0 && waits.get(JAVA_SHORT, 6).toInt() != 0
                                        },
                                        receive = { Libc.recv(errno, descriptors.route, scratch, RECV_BUFFER_SIZE.toLong(), 0) },
                                    )
                                    observationRelay.record(resolveJvmNetworkState())
                                }
                                RoutingRecv.Nothing -> Unit
                                RoutingRecv.Ended -> break
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        // Socket torn down out from under the blocking wait, or an FFM
                        // downcall failure — stop monitoring; last known state is retained.
                    }
                }
            } finally {
                descriptors.leave()
            }
        }
    }

    override fun close() {
        (listening as? Listening.Open)?.descriptors?.beginClose()
        scope.cancel()
    }

    private companion object {
        private const val RECV_BUFFER_SIZE = 4096
        private const val POLLFD_SIZE = 8L
        private const val POLLIN: Short = 1
    }
}

/**
 * Linux desktop-JVM [NetworkMonitor] using an `AF_NETLINK` / `NETLINK_ROUTE`
 * socket subscribed to link, IPv4/IPv6 address and IPv4/IPv6 route multicast groups. Event-driven,
 * no native libraries, no polling — the FFM analogue of [LinuxNetworkMonitor].
 */
@InternalNetworkApi
class NetlinkNetworkMonitor : FfmRoutingSocketNetworkMonitor() {
    // A getter: the base class starts its reader before this class's fields are set.
    override val passing: PassingErrnos get() = LINUX_ERRNOS

    init {
        start()
    }

    override fun openRoutingSocket(): Int {
        val fd = Libc.socket(AF_NETLINK, SOCK_RAW, NETLINK_ROUTE)
        if (fd < 0) return -1

        Arena.ofConfined().use { arena ->
            // struct sockaddr_nl { u16 nl_family; u16 nl_pad; u32 nl_pid; u32 nl_groups; } — 12 bytes
            val addr = arena.allocate(SOCKADDR_NL_SIZE.toLong())
            addr.fill(0)
            addr.set(JAVA_SHORT, 0, AF_NETLINK.toShort())
            addr.set(JAVA_INT, 8, NETLINK_GROUPS)
            if (Libc.bind(fd, addr, SOCKADDR_NL_SIZE) < 0) {
                Libc.close(fd)
                return -1
            }
        }
        return fd
    }

    private companion object {
        private const val AF_NETLINK = 16
        private const val SOCK_RAW = 3
        private const val NETLINK_ROUTE = 0
        private const val SOCKADDR_NL_SIZE = 12

        // RTMGRP_LINK (0x1) | RTMGRP_IPV4_IFADDR (0x10) | RTMGRP_IPV6_IFADDR (0x100), and the routes, which alone decide
        // LinkLocal or Routable and change with no link or address event: RTMGRP_IPV4_ROUTE (0x40) | RTMGRP_IPV6_ROUTE (0x400)
        private const val NETLINK_GROUPS = 0x1 or 0x10 or 0x100 or 0x40 or 0x400

        /** asm-generic/errno.h */
        private val LINUX_ERRNOS = PassingErrnos(nothingThere = 11, messagesLost = 105)
    }
}

/**
 * macOS desktop-JVM [NetworkMonitor] using a `PF_ROUTE` routing socket — the BSD
 * analogue of netlink. Every routing/interface/address change is delivered as a
 * routing message; any message but a lookup's miss triggers a re-check ([darwinRoutingMessage]).
 *
 * Compile-faithful on non-macOS hosts (pure JDK FFM); the `PF_ROUTE` socket only
 * exists at runtime on Darwin. Deliberately NOT `NWPathMonitor`: its Objective-C
 * completion block is not FFM-friendly.
 */
@InternalNetworkApi
class RouteNetworkMonitor : FfmRoutingSocketNetworkMonitor() {
    // A getter: the base class starts its reader before this class's fields are set.
    override val passing: PassingErrnos get() = DARWIN_ERRNOS

    init {
        start()
    }

    // PF_ROUTE sockets need no bind(): the kernel delivers all routing messages.
    override fun openRoutingSocket(): Int = Libc.socket(PF_ROUTE, SOCK_RAW, 0)

    override fun said(scratch: MemorySegment): RoutingRecv = darwinRoutingMessage(scratch.get(JAVA_BYTE, RTM_TYPE_AT).toInt() and 0xff)

    private companion object {
        /** `struct rt_msghdr { u_short rtm_msglen; u_char rtm_version; u_char rtm_type; … }`, as in every message of this socket. */
        private const val RTM_TYPE_AT = 3L
        private const val PF_ROUTE = 17
        private const val SOCK_RAW = 3

        /** xnu bsd/sys/errno.h */
        private val DARWIN_ERRNOS = PassingErrnos(nothingThere = 35, messagesLost = 55)
    }
}
