@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche

import android.net.Network
import com.ditchoom.buffer.bytes
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.RadioNetworkRequest
import com.ditchoom.network.RadioNetworkState
import com.ditchoom.network.RadioRequestRefusal
import com.ditchoom.quic.PinnedRadioUnavailable
import com.ditchoom.quic.PinnedRadioUnavailableException
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.DatagramSocketPin
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

/** `Network.bindSocket` pins a socket to either radio. */
internal actual val platformPinnableRadios: Set<NetworkKind.Radio> = setOf(NetworkKind.Wifi, NetworkKind.Cellular)

/**
 * Request [radio]'s network for as long as [lifetime] runs, and pin every socket to it once the
 * platform produces it. A request the platform refuses, or does not answer within [bound], fails the
 * connect with a [PinnedRadioUnavailableException].
 */
internal actual suspend fun pinnedRadioOpener(
    radio: NetworkKind.Radio,
    bound: Duration,
    lifetime: Job,
): ConnectedUdpOpener {
    val request = RadioNetworkRequest.open(radio)
    // Runs at once if the connection has already ended, so the request cannot outlive it.
    lifetime.invokeOnCompletion { request.close() }
    val settled =
        withTimeoutOrNull(bound) { request.state.filterIsInstance<RadioNetworkState.Answered>().first() }
            ?: throw PinnedRadioUnavailableException(radio, PinnedRadioUnavailable.NotAttached(bound))
    return when (settled) {
        is RadioNetworkState.Attached -> pinnedTo(settled.network)
        is RadioNetworkState.Refused ->
            throw PinnedRadioUnavailableException(radio, unavailableOf(settled.reason))
        // Only [lifetime] closes the request: the connect it belonged to has already been torn down.
        RadioNetworkState.Closed -> throw CancellationException("the connection ended while $radio was requested")
    }
}

/** Opens every socket pinned to [network] with `Network.bindSocket`, whatever the default network is. */
internal fun pinnedTo(network: Network): ConnectedUdpOpener {
    val pin = DatagramSocketPin { socket -> network.bindSocket(socket) }
    return ConnectedUdpOpener { to, from, receiveBufferSize, bufferFactory ->
        UdpSocket.connect(to, from, receiveBufferSize.bytes, bufferFactory, pin)
    }
}

/** A refusal of the radio request as the connect's [PinnedRadioUnavailable]. */
internal fun unavailableOf(reason: RadioRequestRefusal): PinnedRadioUnavailable =
    when (reason) {
        is RadioRequestRefusal.MissingPermission -> PinnedRadioUnavailable.NotPermitted(reason.cause)
        RadioRequestRefusal.NoApplicationContext -> PinnedRadioUnavailable.NoPlatformContext
        is RadioRequestRefusal.TooManyRequests -> PinnedRadioUnavailable.NotPermitted(reason.cause)
    }
