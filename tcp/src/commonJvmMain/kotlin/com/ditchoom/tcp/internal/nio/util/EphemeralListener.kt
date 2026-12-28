package com.ditchoom.tcp.internal.nio.util

import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.tcp.WhileDialing
import com.ditchoom.tcp.wrapJvmException
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.NetworkChannel
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import kotlin.time.Duration.Companion.milliseconds

private const val MAX_EPHEMERAL_ATTEMPTS = 16
private val LOOPBACK_PROOF_TIMEOUT = 500.milliseconds

/** Whether a connection to a listener's port on IPv4 loopback reaches that listener. */
internal sealed interface LoopbackReach {
    /** The connection was queued on the listener. */
    data object Reaches : LoopbackReach

    /** The connection completed, but another socket owns that port on IPv4 and took it. */
    data object Intercepted : LoopbackReach

    /** No connection could be made to prove either way, as on a host without IPv4 loopback. */
    data object Unverifiable : LoopbackReach
}

/**
 * Binds a listener on every interface at an ephemeral port that IPv4 loopback clients actually reach.
 *
 * On Darwin a dual-stack wildcard listener does not own the IPv4 half of its port. The OS draws the port from the IPv6
 * table, so it can hand out a port another process already holds on `127.0.0.1` or `0.0.0.0`; the bind succeeds and
 * every IPv4 connection then completes against the other socket while this listener stays silent. So each candidate is
 * proven by connecting to it over IPv4 loopback and accepting that connection; a [LoopbackReach.Intercepted] candidate
 * is closed and another drawn. The proof connection is consumed here. Other platforms refuse such a bind themselves, so
 * there the proof succeeds at once.
 *
 * The draw and proof are blocking calls on [Dispatchers.IO] that a cancelled caller interrupts; the listener is returned
 * still blocking, its mode the caller's to set. [bind] opens one candidate and [dial] names the address the proof
 * connects to; both are parameters so a test can stand a stranger in front of a candidate.
 *
 * @throws SocketIOException when [MAX_EPHEMERAL_ATTEMPTS] candidates were all intercepted.
 */
internal suspend fun bindEphemeralServerChannel(
    backlog: Int,
    bind: () -> ServerSocketChannel = { openEphemeralServerChannel(backlog) },
    dial: (ServerSocketChannel) -> InetSocketAddress = ::loopbackAddressOf,
): ServerSocketChannel = drawReachable(bind) { candidate -> runInterruptible(Dispatchers.IO) { candidate.loopbackReach(dial(candidate)) } }

/**
 * Draws candidates from [bind] until [prove] says IPv4 loopback reaches one, closing each that is intercepted. [LoopbackReach.Unverifiable]
 * (the proof's connection could not be made at all: no IPv4 loopback, a connect that timed out on a loaded host, no ephemeral port left to
 * dial from) hands the candidate over, as the doc of [bindEphemeralServerChannel] says. Internal so that the draw's rule is held by a test with a
 * [prove] of its own, not by a stranger on a real socket that a slow connect turns into Unverifiable.
 */
internal suspend fun <C : NetworkChannel> drawReachable(
    bind: () -> C,
    prove: suspend (C) -> LoopbackReach,
): C {
    // Why the last candidate was refused, for the fault that reports all of them refused.
    var last: IoFault = IoFault.PortUnavailable(Port(Port.MIN), PlatformDetail.of("no port was drawn"))
    repeat(MAX_EPHEMERAL_ATTEMPTS) {
        val candidate = bind()
        val reach =
            try {
                prove(candidate)
            } catch (e: Throwable) {
                // A cancelled caller must not be handed, or leak, a candidate; its cancellation outranks the failure it caused.
                candidate.blockingClose()
                currentCoroutineContext().ensureActive()
                throw e
            }
        when (reach) {
            LoopbackReach.Reaches, LoopbackReach.Unverifiable -> return candidate
            LoopbackReach.Intercepted -> {
                last =
                    IoFault.PortUnavailable(
                        Port((candidate.localAddress as InetSocketAddress).port),
                        PlatformDetail.of("IPv4 loopback reached another socket"),
                    )
                candidate.blockingClose()
            }
        }
    }
    throw TransportException(IoFault.NoEphemeralPort(MAX_EPHEMERAL_ATTEMPTS, PlatformDetail.None, last))
}

/** [loopbackReach] for a blocking plain-NIO listener; an interrupt of the calling thread closes both channels and propagates. */
internal fun ServerSocketChannel.loopbackReach(dial: InetSocketAddress): LoopbackReach {
    val client = SocketChannel.open()
    try {
        try {
            client.socket().connect(dial, LOOPBACK_PROOF_TIMEOUT.inWholeMilliseconds.toInt())
        } catch (e: ClosedByInterruptException) {
            throw e
        } catch (e: IOException) {
            return LoopbackReach.Unverifiable
        }
        // The timeout is the adaptor's own: the listener's later accepts are the channel's, which ignore it.
        val adaptor = socket()
        adaptor.soTimeout = LOOPBACK_PROOF_TIMEOUT.inWholeMilliseconds.toInt()
        return try {
            adaptor.accept().close()
            LoopbackReach.Reaches
        } catch (e: java.net.SocketTimeoutException) {
            LoopbackReach.Intercepted
        }
    } finally {
        client.blockingClose()
    }
}

private fun openEphemeralServerChannel(backlog: Int): ServerSocketChannel {
    val channel = ServerSocketChannel.open()
    try {
        // socket().bind, not bind(): ServerSocketChannel.bind needs Android API 24.
        channel.socket().bind(null, backlog)
        return channel
    } catch (e: Throwable) {
        channel.blockingClose()
        throw e
    }
}

private fun loopbackAddressOf(listener: NetworkChannel) =
    InetSocketAddress(InetAddress.getByName("127.0.0.1"), (listener.localAddress as InetSocketAddress).port)

/**
 * Whether this host's kernel lets a SO_REUSEADDR bind sit over a live listener on an overlapping address, so that the probes in
 * [requirePortNotHeldElsewhere] are needed. Darwin and the BSDs do; Linux (Android included) and Windows refuse the overlap in
 * `bind` themselves, and there the probes only add false refusals: a wildcard probe is refused by a listener on a different
 * address that does not overlap the bind at all (`::1:P` held, `127.0.0.1:P` asked for).
 */
internal fun hostLetsReuseAddrOverlapListeners(osName: String = System.getProperty("os.name").orEmpty()): Boolean {
    val os = osName.lowercase()
    return !(os.startsWith("linux") || os.startsWith("windows"))
}

/**
 * Refuses a named [port] that another listener holds on any address this process's bind could overlap.
 *
 * A listener the JDK opens has SO_REUSEADDR, and on Darwin a bind with that option goes through next to a listener on the
 * same port at a different address: a wildcard over `127.0.0.1:P` or `127.0.0.1:P` over a wildcard. The newcomer then takes
 * every connection to the overlapped address and the first listener is silently deaf. An exact duplicate is still refused,
 * so a bind of each of the two addresses a client of this host dials, every address and IPv4 loopback, finds a holder of
 * either. Both are closed unlistened, which leaves no TIME_WAIT. Only on a host that needs it
 * ([hostLetsReuseAddrOverlapListeners]); the others refuse a true overlap in the real bind, and only that.
 *
 * @throws java.net.BindException when a probe is refused.
 */
internal fun requirePortNotHeldElsewhere(
    port: Int,
    probing: Boolean = hostLetsReuseAddrOverlapListeners(),
) {
    if (!probing) return
    val everyAddress = InetSocketAddress(port)
    val loopback = InetSocketAddress(InetAddress.getByName("127.0.0.1"), port)
    for (address in listOf(everyAddress, loopback)) {
        val probe = ServerSocketChannel.open()
        try {
            probe.socket().bind(address)
        } catch (e: java.net.BindException) {
            // Darwin asks privilege for a bind of a specific address below 1024 and for none of every address, so a normal user's
            // probe of 127.0.0.1 there is refused for what it is, not for a holder: the real bind decides what the caller may do.
            if (address !== loopback || !refusedForPrivilege(e, port)) throw e
        } finally {
            probe.blockingClose()
        }
    }
}

/** Whether [e], a refused bind of [port], is the system's privilege refusal (read as the caller's own bind reads it). */
private fun refusedForPrivilege(
    e: java.net.BindException,
    port: Int,
): Boolean = wrapJvmException(e, WhileDialing.Binding(LocalPort.At(Port(port)))).failure is TransportFailure.Listen.PermissionDenied
