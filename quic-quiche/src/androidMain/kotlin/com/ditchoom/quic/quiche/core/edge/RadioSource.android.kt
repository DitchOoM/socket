package com.ditchoom.quic.quiche.core.edge

import android.net.Network
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.RadioNetworkRequest
import com.ditchoom.network.RadioNetworkState
import com.ditchoom.network.RadioRequestRefusal
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.NetworkRefusal
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlin.time.Duration

/**
 * Android requests either radio's network (`ConnectivityManager.requestNetwork` for `TRANSPORT_WIFI` or
 * `TRANSPORT_CELLULAR` + `INTERNET`) as the request is opened, and pins the socket to the network it produces with
 * `android_setsocknetwork` on its handle (Android's stack is `qnet`). One not answered within
 * the bound, or refused, is the radio's typed unavailability; a network lost after it attached is
 * [RadioNow.Lost], and the one the radio gets in its place is told with its own pin. Letting the request go unregisters its callback on the setup lane, never on the caller's thread.
 */
internal actual val radioSourceOfThisRuntime: RadioSource =
    RadioSource.Pinnable(setOf(NetworkKind.Wifi, NetworkKind.Cellular)) { radio ->
        val request = RadioNetworkRequest.open(radio)
        requestOf(request.state, request::close, radio)
    }

/** Where a request is let go: the setup lane, as unregistering a callback is a blocking call into the system. */
private val releases = CoroutineScope(setupLane + CoroutineName("quic-core/radio-release"))

/** A registered request for [radio]'s network, which [state] reports and [close] unregisters, as the core's request. */
internal fun requestOf(
    state: StateFlow<RadioNetworkState>,
    close: () -> Unit,
    radio: NetworkKind.Radio,
): RadioRequest =
    RadioRequest(
        answer = { bound -> answerOf(state, radio, bound) },
        release = { releases.launch { close() } },
    )

/** What a radio's request answered first: the platform, or the bound passing. */
private sealed interface Answer {
    class Of(
        val state: RadioNetworkState.Answered,
    ) : Answer

    data object TimedOut : Answer
}

private suspend fun answerOf(
    state: StateFlow<RadioNetworkState>,
    radio: NetworkKind.Radio,
    bound: Duration,
): RadioAnswer {
    val answer =
        merge<Answer>(
            state.filterIsInstance<RadioNetworkState.Answered>().map(Answer::Of),
            flow {
                delay(bound)
                emit(Answer.TimedOut)
            },
        ).first()
    return when (answer) {
        is Answer.TimedOut -> RadioAnswer.Unavailable(NetworkRefusal.NoneIsHere)
        is Answer.Of ->
            when (val now = answer.state) {
                is RadioNetworkState.Attached ->
                    RadioAnswer.Attached(pinOn(radio, now.network), statesOf(state, radio))
                is RadioNetworkState.Refused -> RadioAnswer.Unavailable(refusalOf(now.reason))
                is RadioNetworkState.Closed -> RadioAnswer.Unavailable(NetworkRefusal.NoneIsHere)
            }
    }
}

/** What the platform's refusal of a radio's request is to the dial. */
internal fun refusalOf(reason: RadioRequestRefusal): NetworkRefusal =
    when (reason) {
        is RadioRequestRefusal.MissingPermission, is RadioRequestRefusal.TooManyRequests -> NetworkRefusal.NotPermitted
        is RadioRequestRefusal.NoApplicationContext -> NetworkRefusal.CannotChoose
    }

/** The pin that puts a socket on [network], which is [radio]'s. */
private fun pinOn(
    radio: NetworkKind.Radio,
    network: Network,
): SocketPin.Network = SocketPin.Network(NetworkId.Link(radio, network.networkHandle), NetworkPin.Handle(network.networkHandle))

/** Which network [state] has for [radio]. */
private fun statesOf(
    state: StateFlow<RadioNetworkState>,
    radio: NetworkKind.Radio,
): Flow<RadioNow> =
    state
        .map { now ->
            when (now) {
                is RadioNetworkState.Attached -> RadioNow.Attached(pinOn(radio, now.network))
                is RadioNetworkState.Requesting, is RadioNetworkState.Refused, is RadioNetworkState.Closed -> RadioNow.Lost
            }
        }
