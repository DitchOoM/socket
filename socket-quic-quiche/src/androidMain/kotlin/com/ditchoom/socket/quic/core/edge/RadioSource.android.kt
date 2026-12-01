package com.ditchoom.socket.quic.core.edge

import android.net.Network
import com.ditchoom.socket.RadioNetworkRequest
import com.ditchoom.socket.RadioNetworkState
import com.ditchoom.socket.RadioRequestRefusal
import com.ditchoom.socket.quic.PinnedRadioUnavailable
import com.ditchoom.socket.quic.core.ready.NetStack
import com.ditchoom.socket.quic.core.ready.netStackOfThisRuntime
import com.ditchoom.socket.quic.core.udp.PinHandle
import com.ditchoom.socket.quic.core.udp.SocketPin
import com.ditchoom.socket.quic.core.udp.handleOf
import com.ditchoom.socket.quic.core.udp.pinTo
import com.ditchoom.socket.transport.NetworkId
import com.ditchoom.socket.transport.NetworkKind
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlin.time.Duration

/**
 * Android requests either radio's network (`ConnectivityManager.requestNetwork` for `TRANSPORT_WIFI` or
 * `TRANSPORT_CELLULAR` + `INTERNET`) and pins the socket to the network it produces: the JDK stack with
 * `Network.bindSocket`, the native stack with `android_setsocknetwork` on its handle. The request is held until the
 * connection lets it go; one not answered within the bound, or refused, is the radio's typed unavailability.
 */
internal actual val radioSourceOfThisRuntime: RadioSource =
    RadioSource.Pinnable(setOf(NetworkKind.Wifi, NetworkKind.Cellular)) { radio, bound -> take(radio, bound) }

/** What a radio's request answered first: the platform, or the bound passing. */
private sealed interface Answer {
    class Of(
        val state: RadioNetworkState.Answered,
    ) : Answer

    data object TimedOut : Answer
}

private suspend fun take(
    radio: NetworkKind.Radio,
    bound: Duration,
): RadioTaken {
    val request = RadioNetworkRequest.open(radio)
    val answer =
        merge<Answer>(
            request.state.filterIsInstance<RadioNetworkState.Answered>().map(Answer::Of),
            flow {
                delay(bound)
                emit(Answer.TimedOut)
            },
        ).first()
    return when (answer) {
        is Answer.TimedOut -> RadioTaken.Unavailable(PinnedRadioUnavailable.NotAttached(bound)).also { request.close() }
        is Answer.Of ->
            when (val state = answer.state) {
                is RadioNetworkState.Attached ->
                    RadioTaken.Attached(
                        SocketPin.Network(NetworkId.Link(radio, state.network.networkHandle), pinOf(state.network)),
                        request::close,
                    )
                is RadioNetworkState.Refused -> RadioTaken.Unavailable(unavailableOf(state.reason)).also { request.close() }
                is RadioNetworkState.Closed -> RadioTaken.Unavailable(PinnedRadioUnavailable.NotAttached(bound))
            }
    }
}

/** [network] in the form this runtime's stack pins a socket with. */
private fun pinOf(network: Network): PinHandle =
    when (netStackOfThisRuntime) {
        is NetStack.Jdk -> pinTo(network)
        is NetStack.Native -> handleOf(network)
    }

private fun unavailableOf(reason: RadioRequestRefusal): PinnedRadioUnavailable =
    when (reason) {
        is RadioRequestRefusal.MissingPermission -> reason.let { (refused) -> PinnedRadioUnavailable.NotPermitted(refused) }
        is RadioRequestRefusal.NoApplicationContext -> PinnedRadioUnavailable.NoPlatformContext
    }
