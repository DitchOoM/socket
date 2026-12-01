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
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlin.time.Duration

/**
 * Android requests either radio's network (`ConnectivityManager.requestNetwork` for `TRANSPORT_WIFI` or
 * `TRANSPORT_CELLULAR` + `INTERNET`) as the request is opened, and pins the socket to the network it produces: the JDK
 * stack with `Network.bindSocket`, the native stack with `android_setsocknetwork` on its handle. One not answered within
 * the bound, or refused, is the radio's typed unavailability; a network lost or replaced after it attached is
 * [RadioNow.Lost]. Letting the request go unregisters its callback on the setup lane, never on the caller's thread.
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
        is Answer.TimedOut -> RadioAnswer.Unavailable(PinnedRadioUnavailable.NotAttached(bound))
        is Answer.Of ->
            when (val now = answer.state) {
                is RadioNetworkState.Attached ->
                    RadioAnswer.Attached(
                        SocketPin.Network(NetworkId.Link(radio, now.network.networkHandle), pinOf(now.network)),
                        statesOf(state, now.network),
                    )
                is RadioNetworkState.Refused -> RadioAnswer.Unavailable(unavailableOf(now.reason))
                is RadioNetworkState.Closed -> RadioAnswer.Unavailable(PinnedRadioUnavailable.NotAttached(bound))
            }
    }
}

/** Whether [state] still has [attached]: any other state, another network included, has lost it. */
private fun statesOf(
    state: StateFlow<RadioNetworkState>,
    attached: Network,
): Flow<RadioNow> =
    state
        .map { now ->
            when (now) {
                is RadioNetworkState.Attached -> if (now.network == attached) RadioNow.Attached else RadioNow.Lost
                is RadioNetworkState.Requesting, is RadioNetworkState.Refused, is RadioNetworkState.Closed -> RadioNow.Lost
            }
        }.distinctUntilChanged()

/** [network] in the form this runtime's stack pins a socket with. */
internal fun pinOf(network: Network): PinHandle =
    when (netStackOfThisRuntime) {
        is NetStack.Jdk -> pinTo(network)
        is NetStack.Native -> handleOf(network)
    }

private fun unavailableOf(reason: RadioRequestRefusal): PinnedRadioUnavailable =
    when (reason) {
        is RadioRequestRefusal.MissingPermission -> reason.let { (refused) -> PinnedRadioUnavailable.NotPermitted(refused) }
        is RadioRequestRefusal.NoApplicationContext -> PinnedRadioUnavailable.NoPlatformContext
        is RadioRequestRefusal.TooManyRequests -> reason.let { (refused) -> PinnedRadioUnavailable.NotPermitted(refused) }
    }
