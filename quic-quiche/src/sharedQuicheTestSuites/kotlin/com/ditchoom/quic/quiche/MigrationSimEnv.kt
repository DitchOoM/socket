package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.KeepAlivePolicy
import com.ditchoom.quic.MigrationPolicy
import com.ditchoom.quic.NetworkMonitorSource
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.Tracing
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.udp.SocketAddressCodec
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * One-way latency every simulated path carries unless a scenario says otherwise. 60 ms one way (120 ms round
 * trip) is an ordinary cellular path and is past quiche's ~75 ms abandoned-path loss timer, so the default
 * exercises that timer; a scenario that wants RTT near zero has to ask for it.
 */
internal val DEFAULT_PATH_LATENCY = 60.milliseconds

/**
 * A path written into native memory as a NUL-terminated C string, for quiche's `*_from_pem_file` calls. Named
 * distinctly from the `commonJvmMain` helper so the JVM compilation, which sees both, has no ambiguity.
 */
internal fun simNullTerminated(
    path: String,
    factory: BufferFactory,
): PlatformBuffer {
    val buf = factory.allocate((path.length + 1).bytes)
    buf.writeText(path, Utf8.Strict)
    buf.writeByte(0)
    buf.resetForRead()
    return buf
}

/**
 * Sim options: TLS verification off (self-signed fixture cert), idle long enough not to race the scenario.
 *
 * [migration] defaults to [MigrationPolicy.Manual]; pass [MigrationPolicy.Automatic] with a
 * [NetworkMonitorSource.Supplied] scriptable monitor to put the reactor in charge. [networkMonitor] defaults to a
 * supplied [NetworkMonitor.AlwaysAvailable], so the harness never resolves a real platform monitor.
 */
internal fun migrationSimOptions(
    idleTimeout: IdleTimeout = (IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout,
    keepAlive: KeepAlivePolicy = KeepAlivePolicy.Off,
    migration: MigrationPolicy = MigrationPolicy.Manual,
    networkMonitor: NetworkMonitorSource = NetworkMonitorSource.Supplied(NetworkMonitor.AlwaysAvailable),
    trace: Tracing = Tracing.Off,
): QuicOptions =
    QuicOptions.Default
        .withApplicationProtocols(listOf(ApplicationProtocol("migsim")))
        .withPeerVerification(PeerVerification.Skipped)
        .withIdleTimeout(idleTimeout)
        .withMigration(migration)
        .withNetworkMonitor(networkMonitor)
        .withTrace(trace)
        .withKeepAlive(keepAlive)

/**
 * Whether this platform can make a simulated connection's quiche draw its own random bytes (packet-number skips,
 * PATH_CHALLENGE data) from the run's seed. A run is a function of its seed only where those draws follow it.
 */
internal sealed interface SimDraws {
    /** No simulation library is built for this platform: quiche's draws are BoringSSL's, and no seeded run starts. */
    object Unseedable : SimDraws

    /** [over] is the api a simulated connection's driver calls, for the run's seed and the connection's role. */
    class Seeded(
        val over: (api: QuicheApi, seed: Long, role: QuicRole) -> QuicheApi,
    ) : SimDraws
}

/** A seeded simulation was started on a platform whose quiche cannot be seeded. */
internal class SimNotSeedableException : IllegalStateException("this platform has no simulation quiche library to seed")

/**
 * What a simulated run takes from the platform rather than the scenario: the `libquiche` binding to drive, this
 * target's test certificates, the C `sockaddr` layout its OS uses, and how quiche's own random draws follow the
 * sim's seed.
 */
internal class MigrationSimEnv(
    val api: QuicheApi,
    val certChainPath: String,
    val privKeyPath: String,
    val codec: SocketAddressCodec,
    val draws: SimDraws,
    val skips: PacketSkips = PacketSkips.Untold,
)

/** Whether an end's quiche skips a packet number before a packet: as it draws, or as a recording says. */
internal enum class PacketNumber { AsDrawn, Kept, Skipped }

/** Who decides where quiche skips a packet number. */
internal sealed interface PacketSkips {
    /** quiche alone, by its own draws. A recording that says where its quiche skipped cannot be replayed so. */
    data object Untold : PacketSkips

    /** Its caller: only the simulation library can be told. */
    fun interface Told : PacketSkips {
        /** Says whether quiche on this thread skips a packet number before the next packet. */
        fun tell(next: PacketNumber)
    }
}
