@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport.network

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.shared
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Redial
import com.ditchoom.sansio.Watch
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LookedUpOffChoice
import com.ditchoom.transport.NetworkChoice
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.RedialHints
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CancellationException

/**
 * This configuration with [network] as the monitor its connections hear the network from.
 *
 * A QUIC connection watches it for as long as it lives: to move to another network (`ClientMigration.WhenPossible`), and to say what the
 * network was doing when it ended. Without this call it watches the process-shared monitor; to watch none, pass
 * [NetworkMonitor.AlwaysAvailable].
 *
 * A session hears it while it waits to dial again: the network worth trying or another
 * network means dial now (paced; see `Reconnect.withHintPace`), no network means the slow offline pace. A one-off
 * `connect` over TCP never reads it: it always dials and answers by its own timeout, since a monitor can be late or wrong.
 *
 * What the monitor reports while a session waits is told to the config's observer as [NetworkChanged]. A UI that shows
 * the network all the time collects [NetworkMonitor.state] itself. The monitor starts at the first wait, not before, and the default is the process-shared one, which nothing here closes.
 * [network] chooses another (a test's); one that cannot be had (Android without `ACCESS_NETWORK_STATE`, say) or
 * [NetworkMonitor.AlwaysAvailable] means the plain backoff, never an error.
 *
 * ```kotlin skip="the machines are the protocol's own"
 * val config = TransportConfig.Default.withNetworkMonitor()
 * Session(MqttMachines(), Limits.Default, Reconnect.Default).runOn(TcpConnection.transport(Dial("broker.example.com", 1883), config))
 * ```
 */
@ExperimentalSansIoApi
public fun TransportConfig.withNetworkMonitor(network: suspend () -> NetworkMonitor = { NetworkMonitor.shared() }): TransportConfig =
    withRedialHints(NetworkHints(NetworkRedial(network), network))

/**
 * The monitor [withNetworkMonitor] gave this configuration, asked for now, or the process-shared one when it gave none; the caller's or the
 * process's to close, never a connection's. One that cannot be had is [NetworkMonitor.AlwaysAvailable], as for a session's redials.
 */
@InternalSocketApi
public suspend fun TransportConfig.networkMonitor(): NetworkMonitor =
    when (val hints = redialHints) {
        is NetworkHints ->
            try {
                hints.network()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                NetworkMonitor.AlwaysAvailable
            }
        else -> NetworkMonitor.shared()
    }

private class NetworkHints(
    private val redials: NetworkRedial,
    val network: suspend () -> NetworkMonitor,
) : RedialHints {
    override suspend fun idle(
        clock: Clock,
        until: Nanos,
        redial: Redial,
    ) = redials.idle(clock, until, redial, Watch.Off)

    override suspend fun idle(
        clock: Clock,
        until: Nanos,
        redial: Redial,
        watch: Watch,
    ) = redials.idle(clock, until, redial, watch)

    override fun toString(): String = "NetworkMonitor"
}

/**
 * This configuration using only the networks [allowed] names. A dial goes out over one of them, or fails with
 * [TransportFailure.Connect.NoAllowedNetwork]; it never takes the system's default route instead. It replaces the choice made before, and
 * changes nothing for a connection that is open.
 *
 * ```kotlin
 * val noMobile = TransportConfig.Default.withNetworks(AllowedNetworks.allBut(InterfaceKind.Cellular))
 * ```
 *
 * - **No allowed network now:** the dial fails at once, as [NetworkRefusal.NoneIsHere] (`FailureKind.Offline`). A session with a reconnect
 *   plan dials again, and each dial asks anew. Where mobile is all that is allowed, Android is asked for it, within the config's connect timeout.
 * - **A VPN over an allowed network counts as that network;** a choice goes around a VPN only with [TransportConfig.withAroundVpn].
 * - **Who can choose:** TCP, UDP, QUIC and all that runs over them: on Android and Apple by kind (Wi-Fi, mobile) or address; on Linux and on a JVM on Linux or
 *   macOS by the interface's name or address too. Windows, Node and browsers cannot: a dial answers [NetworkRefusal.CannotChoose] and sends nothing. This host itself
 *   (loopback) is always reached.
 * - **A TCP connection cannot move.** When its network goes, it ends with [TransportFailure.Closed.NetworkLost], which names the network. QUIC moves where it
 *   may, else waits. A VPN that comes up ends neither: a new dial goes into it, and what runs finishes or, for QUIC, moves there ([withIntoVpn]).
 * - **A name is looked up on the network itself** for TCP and UDP on Android. Elsewhere the system looks it up, maybe over another network; an observer is told
 *   ([LookedUpOffChoice]).
 * - **A listener** is reached where it is bound: its bind address chooses, and it refuses a config with a choice
 *   ([TransportFailure.Listen.ChoosesNoNetwork]). So do `bindUdpMulticast` and `openDatagramLink`. `bindUdp` is put on the network, or refused with
 *   [TransportFailure.Listen.NoAllowedNetwork]; on it, it reaches no peer on this host.
 */
fun TransportConfig.withNetworks(allowed: AllowedNetworks): TransportConfig =
    withNetworkChoice(if (allowed == AllowedNetworks.All) NetworkChoice.Any else NetworkChoice.Of(allowed, ThisDevicesNetworks))
