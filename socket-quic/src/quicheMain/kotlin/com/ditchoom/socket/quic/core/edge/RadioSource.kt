package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.MigrationPolicy
import com.ditchoom.socket.quic.PinnedRadioUnavailable
import com.ditchoom.socket.quic.core.udp.SocketPin
import com.ditchoom.socket.transport.NetworkKind
import kotlinx.coroutines.flow.Flow
import kotlin.time.Duration

/** Where a connection pinned to a radio gets that radio's network on this runtime. */
internal sealed interface RadioSource {
    /** No socket can be pinned to a radio here: [MigrationPolicy.Pinned] is refused typed. */
    data object None : RadioSource

    /** A socket can be pinned to each of [radios]; [open] asks for one's network, which the request holds until released. */
    class Pinnable(
        val radios: Set<NetworkKind.Radio>,
        val open: (NetworkKind.Radio) -> RadioRequest,
    ) : RadioSource
}

/**
 * One request for a radio's network, asked as it is made: [answer] waits up to its bound for the platform's answer, and
 * [release] lets the request go, off the caller's thread where letting go blocks; a second release does nothing.
 */
internal class RadioRequest(
    val answer: suspend (Duration) -> RadioAnswer,
    val release: () -> Unit,
)

/** What a radio's request answered. */
internal sealed interface RadioAnswer {
    /** The radio's network, which [pin] pins a socket to; [states] emits each time it is still attached, or lost. */
    class Attached(
        val pin: SocketPin.Network,
        val states: Flow<RadioNow>,
    ) : RadioAnswer

    class Unavailable(
        val reason: PinnedRadioUnavailable,
    ) : RadioAnswer
}

/** Whether a pinned socket's network is still the one the platform attached for its radio. */
internal enum class RadioNow {
    Attached,

    /** The platform lost the network, or attached another one: the pinned socket carries nothing more. */
    Lost,
}

/** Android requests either radio's network; Apple requires either interface type; a desktop JVM and Linux pin none. */
internal expect val radioSourceOfThisRuntime: RadioSource
