@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.Published
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.quic.MigrationPolicy
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicPreSendHold
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.RouteAnswer
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.network.AllowedRoutes
import com.ditchoom.transport.network.BindAnswer
import com.ditchoom.transport.network.FirstRoute
import kotlinx.coroutines.flow.Flow
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/** How a client's first socket opens: on the default route, or pinned to [radio]'s network. */
internal sealed interface FirstPin {
    data object Default : FirstPin

    /** Pinned to [radio]'s network, beside the default one, which [pin] names; [states] says each time it is still attached or lost. */
    class Radio(
        val radio: NetworkKind.Radio,
        val pin: SocketPin.Network,
        val states: Flow<RadioNow>,
    ) : FirstPin
}

/** The network the first socket opens on: the pinned radio's, or [named], the one the monitor names. */
internal fun FirstPin.networkOr(named: NetworkId): NetworkId =
    when (this) {
        is FirstPin.Default -> named
        is FirstPin.Radio -> pin.id
    }

internal fun FirstPin.socketPin(): SocketPin =
    when (this) {
        is FirstPin.Default -> SocketPin.Default
        is FirstPin.Radio -> pin
    }

/** Which network a connect that [routes] bounds opens its first socket on, with the radios this runtime can put a socket on. */
internal fun AllowedRoutes.firstOn(source: RadioSource): FirstRoute =
    first(
        when (source) {
            is RadioSource.None -> emptySet()
            is RadioSource.Pinnable -> source.radios
        },
    )

/**
 * The first socket's pin: none, or the network of the radio that [routes] sends it to, asked of [source]. The wait for the
 * answer keeps no timer of its own: the connect's one deadline ends it, and [wait] says it was waiting, so a radio still
 * unanswered when the deadline passes ends the connect as not attached, every time. The request is handed to [memory] before the
 * wait, so a connect cancelled or past its deadline while it waits lets it go with the rest of its setup, and a failed or
 * ended one with its memory. No allowed network raises [Raised.NoAllowedNetwork].
 */
internal suspend fun firstPinOf(
    routes: AllowedRoutes,
    source: RadioSource,
    memory: EdgeMemory,
    wait: RadioWait,
): FirstPin =
    when (val first = routes.firstOn(source)) {
        is FirstRoute.System -> FirstPin.Default
        is FirstRoute.None -> noNetwork(first.failure)
        is FirstRoute.Of ->
            when (source) {
                is RadioSource.None -> noNetwork(routes.refused(NetworkRefusal.CannotChoose))
                is RadioSource.Pinnable -> {
                    val request = source.open(first.radio)
                    memory.alsoReleases(request.release)
                    wait.began(routes.refused(NetworkRefusal.NoneIsHere))
                    val answer = request.answer(Duration.INFINITE)
                    wait.answered()
                    when (answer) {
                        is RadioAnswer.Attached -> FirstPin.Radio(first.radio, answer.pin, answer.states)
                        is RadioAnswer.Unavailable -> noNetwork(routes.refused(answer.why))
                    }
                }
            }
    }

private fun noNetwork(failure: TransportFailure.Connect.NoAllowedNetwork): Nothing =
    raise(Raised.NoAllowedNetwork(failure), QuicCloseCircumstance.HandshakeFailed)

/** The binding this socket is opened with: the default route's or the radio's network's, as [routes] has it now: a VPN may have come up since the radio was asked for. */
internal fun FirstPin.binding(routes: AllowedRoutes): NetworkBinding =
    when (this) {
        is FirstPin.Default ->
            when (val now = routes.system()) {
                is RouteAnswer.By -> now.route.binding
                is RouteAnswer.Refused -> noNetwork(now.failure)
            }
        is FirstPin.Radio ->
            when (val now = routes.on(pin.pin)) {
                is BindAnswer.By -> now.binding
                is BindAnswer.Refused -> noNetwork(now.failure)
            }
    }

/** [options] as a connection on this pin moves: one on a radio beside the default network stays there, and tells its peer so. */
internal fun FirstPin.optionsFor(options: QuicOptions): QuicOptions =
    when (this) {
        is FirstPin.Default -> options
        is FirstPin.Radio -> options.withMigration(MigrationPolicy.Forbidden)
    }

/**
 * Whether a connect's setup waits for a radio's network: what the connect reads when its deadline passes while
 * the setup lane still holds it. Written on the lane, read by the connect.
 */
@Published
internal class RadioWait {
    private val state = AtomicReference<RadioWaiting>(RadioWaiting.No)

    /** The setup waits for a radio's network from now; a connect that ends while it does ends as [failure]. */
    fun began(failure: TransportFailure.Connect.NoAllowedNetwork) = state.store(RadioWaiting.For(failure))

    /** The radio answered. */
    fun answered() = state.store(RadioWaiting.No)

    /**
     * The end of a connect whose deadline passed with the lane still holding its setup as [held] says: its network not
     * here, if it waited for one, else never sent.
     */
    fun lateEnd(
        deadline: ConnectDeadline,
        held: QuicPreSendHold.SetupLane,
    ): Raised =
        when (val now = state.load()) {
            is RadioWaiting.No -> Raised.ConnEnded(deadline.passedBeforeAnySend(held))
            is RadioWaiting.For -> Raised.NoAllowedNetwork(now.failure)
        }
}

/** Whether a setup waits for a radio. */
private sealed interface RadioWaiting {
    data object No : RadioWaiting

    class For(
        val failure: TransportFailure.Connect.NoAllowedNetwork,
    ) : RadioWaiting
}
